package com.mixinfer.metering.budget;

import com.mixinfer.config.MixInferProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Budget settlement ledger (ADR-005 decisions 2, 3, 4, 5, 8).
 *
 * <p>Owns the global {@link BudgetLedgerState}, the per-request
 * {@link TicketState} dedup map, and the retry failure counter. Two write
 * entries:
 *
 * <ul>
 *   <li>{@link #settleNew(BudgetTicket, SettlementResult)} — first-attempt
 *       settlement, only valid for tickets in {@code ACTIVE}</li>
 *   <li>{@link #retryPending(BudgetTicket, SettlementResult)} — retry after
 *       {@code PERSISTENCE_FAILED}, only valid for tickets in {@code PENDING}</li>
 * </ul>
 *
 * <p><b>Startup fail-closed (ADR-005 decision 4 recovery rule 2).</b>
 * The ledger starts in {@code UNAVAILABLE + STARTUP_NOT_LOADED} and only
 * becomes {@code HEALTHY} after {@link #loadFromDatabase()} completes
 * successfully. A request that arrives before the load finishes is
 * rejected by {@link BudgetEnforcer} rather than admitted against an
 * empty cache.
 *
 * <p><b>Recovery rules (ADR-005 decision 4).</b> The unavailable reason
 * is tracked so recovery can be conditional:
 * <ul>
 *   <li>{@code PERSISTENCE_FAILURES} — auto-recovers when pending is
 *       drained, failure counter resets, and DB writes succeed again</li>
 *   <li>{@code QUEUE_OVERFLOW} — sticky; never auto-recovers, because
 *       {@code unrecoverablePendingAmount} is not in the retry queue</li>
 *   <li>{@code STARTUP_NOT_LOADED} — cleared only by a successful
 *       {@link #loadFromDatabase()}</li>
 * </ul>
 * Per-key quarantine (idempotency conflict, amount overflow) does not
 * affect the global state.
 */
@Component
public class BudgetLedger {

    private static final Logger log = LoggerFactory.getLogger(BudgetLedger.class);

    /** Reason the ledger is UNAVAILABLE; null when HEALTHY or DEGRADED. */
    private enum UnavailableReason {
        STARTUP_NOT_LOADED,
        PERSISTENCE_FAILURES,
        QUEUE_OVERFLOW
    }

    private final BudgetRepository repository;
    private final BudgetCache cache;
    private final BudgetKeyStateRegistry keyStateRegistry;
    private final PendingSettlementQueue queue;
    private final MixInferProperties.BudgetSettings settings;
    private final MixInferProperties properties;

    private final Object stateLock = new Object();
    private volatile BudgetLedgerState state = BudgetLedgerState.UNAVAILABLE;
    private volatile UnavailableReason unavailableReason = UnavailableReason.STARTUP_NOT_LOADED;

    private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
    private final ConcurrentHashMap<String, TicketState> ticketStates = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> ticketToKey = new ConcurrentHashMap<>();
    private final AtomicLong idempotencyConflictCount = new AtomicLong(0);

    public BudgetLedger(BudgetRepository repository,
                        BudgetCache cache,
                        BudgetKeyStateRegistry keyStateRegistry,
                        PendingSettlementQueue queue,
                        MixInferProperties properties) {
        this.repository = repository;
        this.cache = cache;
        this.keyStateRegistry = keyStateRegistry;
        this.queue = queue;
        this.properties = properties;
        this.settings = properties.getBudget();
    }

    // ---------- startup load ----------

    /**
     * Rebuilds {@code persistedAmount} for every configured virtual key
     * from the current month's rows (ADR-005 decision 4 recovery rule 2).
     *
     * <p>Runs on {@link ApplicationReadyEvent} rather than
     * {@code @PostConstruct} because it depends on the
     * {@code budget_settlements} table created by
     * {@code DatabaseInitializer}, and there is no Spring dependency
     * ordering between the two {@code @PostConstruct} methods.
     *
     * <p>Success transitions the ledger {@code UNAVAILABLE +
     * STARTUP_NOT_LOADED -> HEALTHY}. Failure leaves the ledger
     * UNAVAILABLE so that admission is refused until a restart re-loads
     * successfully.
     */
    @EventListener(ApplicationReadyEvent.class)
    void loadFromDatabase() {
        String period = BudgetPeriod.current();
        for (MixInferProperties.VirtualKeyConfig vk : properties.getVirtualKeys()) {
            if (vk.getId() == null || vk.getId().isBlank()) {
                continue;
            }
            try {
                long sum = repository.sumForPeriod(vk.getId(), period);
                if (sum > 0) {
                    PeriodBucket bucket = cache.bucketFor(vk.getId(), period);
                    bucket.withLock(() -> bucket.applyPersisted(sum));
                }
            } catch (RuntimeException e) {
                log.error("Budget ledger load failed at vk={} period={}: {}",
                        vk.getId(), period, e.getMessage());
                synchronized (stateLock) {
                    state = BudgetLedgerState.UNAVAILABLE;
                    unavailableReason = UnavailableReason.STARTUP_NOT_LOADED;
                }
                return;
            }
        }
        synchronized (stateLock) {
            if (state == BudgetLedgerState.UNAVAILABLE
                    && unavailableReason == UnavailableReason.STARTUP_NOT_LOADED) {
                state = BudgetLedgerState.HEALTHY;
                unavailableReason = null;
            }
        }
        log.info("Budget ledger loaded for period={}", period);
    }

    // ---------- settleNew ----------

    /**
     * Normal settlement entry (ADR-005 decision 2).
     *
     * <p>Rejects the call unless the ticket is {@code ACTIVE}. On return
     * the ticket has moved to {@code PERSISTED}, {@code PENDING},
     * {@code UNRECOVERABLE}, or {@code QUARANTINED}.
     */
    public void settleNew(BudgetTicket ticket, SettlementResult settlement) {
        String requestId = ticket.requestId();

        TicketState previous = ticketStates.putIfAbsent(requestId, TicketState.ACTIVE);
        if (previous != null) {
            log.warn("settleNew rejected: ticket state={} requestId={}", previous, requestId);
            return;
        }
        ticketToKey.put(requestId, ticket.virtualKeyId());
        if (!ticketStates.replace(requestId, TicketState.ACTIVE, TicketState.SETTLING)) {
            log.warn("settleNew lost ACTIVE→SETTLING race requestId={}", requestId);
            return;
        }

        PeriodBucket bucket = cache.bucketFor(ticket.virtualKeyId(), ticket.period());
        bucket.withLock(() -> doSettleNew(ticket, settlement, bucket));
    }

    private void doSettleNew(BudgetTicket ticket,
                             SettlementResult settlement,
                             PeriodBucket bucket) {
        String requestId = ticket.requestId();
        Long cost = settlement.costMicrocents();

        try {
            SettlementWriteResult result = repository.save(toRecord(ticket, settlement));

            switch (result) {
                case INSERTED -> {
                    if (cost != null) {
                        bucket.applyPersisted(cost);
                    }
                    tryDecrementActive(bucket);
                    ticketStates.remove(requestId);
                    ticketToKey.remove(requestId);
                    onPersistenceHealthy();
                }
                case DUPLICATE_IDENTICAL -> {
                    tryDecrementActive(bucket);
                    ticketStates.remove(requestId);
                    ticketToKey.remove(requestId);
                    onPersistenceHealthy();
                }
                case IDEMPOTENCY_CONFLICT -> {
                    tryDecrementActive(bucket);
                    onIdempotencyConflict(ticket, requestId);
                }
                case PERSISTENCE_FAILED ->
                        onPersistenceFailed(ticket, settlement, bucket, requestId);
            }
        } catch (ArithmeticException overflow) {
            tryDecrementActive(bucket);
            onOverflow(ticket, bucket, overflow);
        }
    }

    // ---------- retryPending ----------

    /**
     * Retry entry for a previously queued settlement (ADR-005 decision 2).
     *
     * <p>Rejects the call unless the ticket is {@code PENDING}. Returns
     * {@code true} if the ticket remains {@code PENDING} (the retry task
     * should re-enqueue) and {@code false} if it reached a terminal state.
     *
     * <p>Uses {@link TicketState#RETRYING} rather than
     * {@link TicketState#SETTLING}. A retry in flight must remain visible
     * to {@link #hasPendingTickets()} so that a concurrent success on
     * another key cannot recover the ledger to HEALTHY while this
     * retry — and therefore its pending amount — is still outstanding.
     * A first-attempt settlement uses SETTLING because it has no
     * pending amount yet.
     */
    public boolean retryPending(BudgetTicket ticket, SettlementResult settlement) {
        String requestId = ticket.requestId();

        if (!ticketStates.replace(requestId, TicketState.PENDING, TicketState.RETRYING)) {
            log.error("retryPending rejected: ticket state={} requestId={}",
                    ticketStates.get(requestId), requestId);
            return false;
        }

        try {
            PeriodBucket bucket = cache.bucketFor(ticket.virtualKeyId(), ticket.period());
            boolean[] stillPending = {false};
            bucket.withLock(() -> {
                stillPending[0] = doRetryPending(ticket, settlement, bucket);
            });
            return stillPending[0];
        } catch (RuntimeException e) {
            if (ticketStates.replace(requestId, TicketState.RETRYING, TicketState.PENDING)) {
                log.error("retryPending threw unexpectedly; restored to PENDING requestId={}",
                        requestId, e);
            } else {
                log.error("retryPending threw unexpectedly; ticket not in RETRYING requestId={}",
                        requestId, e);
            }
            throw e;
        }
    }

    private boolean doRetryPending(BudgetTicket ticket,
                                   SettlementResult settlement,
                                   PeriodBucket bucket) {
        String requestId = ticket.requestId();
        Long cost = settlement.costMicrocents();

        try {
            SettlementWriteResult result = repository.save(toRecord(ticket, settlement));

            switch (result) {
                case INSERTED, DUPLICATE_IDENTICAL -> {
                    if (cost != null) {
                        bucket.movePendingToPersisted(cost);
                    }
                    tryDecrementActive(bucket);
                    // Remove before onPersistenceHealthy: RETRYING counts as
                    // pending, so leaving it in the map would block self-
                    // recovery even though this ticket just completed.
                    ticketStates.remove(requestId);
                    ticketToKey.remove(requestId);
                    onPersistenceHealthy();
                    return false;
                }
                case IDEMPOTENCY_CONFLICT -> {
                    tryDecrementActive(bucket);
                    onIdempotencyConflict(ticket, requestId);
                    return false;
                }
                case PERSISTENCE_FAILED -> {
                    onRetryPersistenceFailed(requestId);
                    return true;
                }
            }
            return false;
        } catch (ArithmeticException overflow) {
            tryDecrementActive(bucket);
            onOverflow(ticket, bucket, overflow);
            return false;
        }
    }

    // ---------- state transitions ----------

    /**
     * Called on every successful persistence. Resets the failure counter
     * and, when no pending tickets remain, restores HEALTHY from either
     * DEGRADED or UNAVAILABLE + PERSISTENCE_FAILURES.
     *
     * <p>Does not clear QUEUE_OVERFLOW (sticky per ADR-005 decision 5:
     * the unrecoverable amount is not in the retry queue, so a cleared
     * queue does not mean every settlement is persisted).
     */
    private void onPersistenceHealthy() {
        consecutiveFailures.set(0);
        synchronized (stateLock) {
            if (hasPendingTickets()) {
                return;
            }
            if (state == BudgetLedgerState.DEGRADED) {
                state = BudgetLedgerState.HEALTHY;
                return;
            }
            if (state == BudgetLedgerState.UNAVAILABLE
                    && unavailableReason == UnavailableReason.PERSISTENCE_FAILURES) {
                state = BudgetLedgerState.HEALTHY;
                unavailableReason = null;
            }
        }
    }

    /**
     * Handles a first-attempt PERSISTENCE_FAILED (ADR-005 decision 5).
     *
     * <p><b>Ordering is load-bearing.</b> {@code ticketStates.put(PENDING)}
     * and the pending amount update run <em>inside</em> the state lock,
     * before the global state is adjusted. Otherwise a concurrent
     * {@link #onPersistenceHealthy()} on another key could observe an empty
     * PENDING set (this ticket still in SETTLING), recover the ledger to
     * HEALTHY, and then this ticket would enter PENDING with the ledger
     * already marked healthy — defeating {@code degraded-mode: strict}.
     *
     * <p>Enqueue stays outside the state lock (queue operations do not
     * need it). On offer failure every prior mutation is rolled back under
     * the state lock again: ticket to UNRECOVERABLE, amount to
     * unrecoverable, QUEUE_OVERFLOW recorded.
     */
    private void onPersistenceFailed(BudgetTicket ticket,
                                     SettlementResult settlement,
                                     PeriodBucket bucket,
                                     String requestId) {
        int failures = consecutiveFailures.incrementAndGet();
        Long cost = settlement.costMicrocents();

        synchronized (stateLock) {
            // Step 1: make PENDING visible before evaluating global state.
            ticketStates.put(requestId, TicketState.PENDING);
            if (cost != null) {
                bucket.applyPending(cost);
            }

            // Step 2: adjust the global state now that PENDING is visible.
            if (failures >= settings.getPersistenceFailureThreshold()) {
                markUnavailableLocked(UnavailableReason.PERSISTENCE_FAILURES);
            } else if (state == BudgetLedgerState.HEALTHY) {
                state = BudgetLedgerState.DEGRADED;
            }
        }

        // Step 3: enqueue. Visible to the retry task only now.
        boolean enqueued = queue.offer(ticket, settlement);
        if (enqueued) {
            return;
        }

        // Step 4: rollback under the state lock.
        synchronized (stateLock) {
            ticketStates.put(requestId, TicketState.UNRECOVERABLE);
            if (cost != null) {
                bucket.movePendingToUnrecoverable(cost);
            }
            markUnavailableLocked(UnavailableReason.QUEUE_OVERFLOW);
        }
        tryDecrementActive(bucket);
        log.error("Pending queue full; unrecoverable settlement requestId={}", requestId);
    }

    private void onRetryPersistenceFailed(String requestId) {
        int failures = consecutiveFailures.incrementAndGet();
        synchronized (stateLock) {
            // RETRYING -> PENDING first, so hasPendingTickets observes
            // this ticket if another onPersistenceHealthy slips in.
            ticketStates.replace(requestId, TicketState.RETRYING, TicketState.PENDING);
            if (failures >= settings.getPersistenceFailureThreshold()) {
                markUnavailableLocked(UnavailableReason.PERSISTENCE_FAILURES);
            } else if (state == BudgetLedgerState.HEALTHY) {
                state = BudgetLedgerState.DEGRADED;
            }
        }
    }

    private void onIdempotencyConflict(BudgetTicket ticket, String requestId) {
        keyStateRegistry.quarantine(ticket.virtualKeyId());
        idempotencyConflictCount.incrementAndGet();
        ticketStates.put(requestId, TicketState.QUARANTINED);
        log.error("Idempotency conflict requestId={} vk={} quarantined",
                requestId, ticket.virtualKeyId());
    }

    private void onOverflow(BudgetTicket ticket, PeriodBucket bucket, ArithmeticException e) {
        keyStateRegistry.quarantine(ticket.virtualKeyId());
        ticketStates.put(ticket.requestId(), TicketState.QUARANTINED);
        log.error("Amount overflow requestId={} vk={} quarantined",
                ticket.requestId(), ticket.virtualKeyId(), e);
    }

    /**
     * Transitions to UNAVAILABLE with the given reason, respecting the
     * stickiness of QUEUE_OVERFLOW. Caller must hold {@link #stateLock}.
     */
    private void markUnavailableLocked(UnavailableReason reason) {
        // QUEUE_OVERFLOW is sticky: lower-severity reasons cannot overwrite
        // it. The reverse is allowed — a later queue overflow over a
        // PERSISTENCE_FAILURES state correctly records the more severe
        // cause.
        if (unavailableReason == UnavailableReason.QUEUE_OVERFLOW
                && reason != UnavailableReason.QUEUE_OVERFLOW) {
            return;
        }
        state = BudgetLedgerState.UNAVAILABLE;
        unavailableReason = reason;
    }

    /**
     * Moves a PENDING ticket to UNRECOVERABLE when the retry task cannot
     * re-enqueue it after a failed attempt (queue capacity was consumed
     * by new settlements during the drain).
     *
     * <p>Uses a CAS from PENDING to UNRECOVERABLE so a ticket that has
     * already progressed (or is mid-flight in another thread) is left
     * alone. On success, the pending amount moves to unrecoverable and
     * the ledger records QUEUE_OVERFLOW.
     */
    public void markUnrecoverable(BudgetTicket ticket, SettlementResult settlement) {
        String requestId = ticket.requestId();
        if (!ticketStates.replace(requestId, TicketState.PENDING, TicketState.UNRECOVERABLE)) {
            // Not PENDING anymore — already terminal or being settled.
            // Leave it alone.
            return;
        }

        PeriodBucket bucket = cache.bucketFor(ticket.virtualKeyId(), ticket.period());
        Long cost = settlement.costMicrocents();
        bucket.withLock(() -> {
            if (cost != null) {
                bucket.movePendingToUnrecoverable(cost);
            }
            tryDecrementActive(bucket);
        });
        synchronized (stateLock) {
            markUnavailableLocked(UnavailableReason.QUEUE_OVERFLOW);
        }
        log.error("Retry re-enqueue failed; unrecoverable settlement requestId={}",
                requestId);
    }

    // ---------- helpers ----------

    private BudgetSettlementRecord toRecord(BudgetTicket ticket, SettlementResult settlement) {
        return new BudgetSettlementRecord(
                ticket.requestId(),
                ticket.virtualKeyId(),
                ticket.period(),
                settlement.costMicrocents(),
                settlement.pricingVersion(),
                settlement.usageSource(),
                settlement.settlementStatus(),
                ticket.budgetVersion(),
                Instant.now());
    }

    /**
     * Decrements the bucket's active ticket counter when non-zero.
     *
     * <p>The counter is diagnostic only. Test code that calls the ledger
     * directly without going through {@code BudgetEnforcer} will never
     * have incremented it; underflow in that case would be noisy and
     * meaningless. Production admission always increments first, so the
     * "skip when zero" path is not exercised in real traffic.
     */
    private void tryDecrementActive(PeriodBucket bucket) {
        if (bucket.activeTicketCount() > 0) {
            bucket.decrementActive();
        }
    }

    private boolean hasPendingTickets() {
        for (TicketState s : ticketStates.values()) {
            if (s == TicketState.PENDING || s == TicketState.RETRYING) {
                return true;
            }
        }
        return false;
    }

    // ---------- read accessors for enforcer / admin ----------

    public BudgetLedgerState getState() {
        return state;
    }

    /** Returns the current unavailable reason, or null when HEALTHY or DEGRADED. */
    public String getUnavailableReason() {
        UnavailableReason r = unavailableReason;
        return r == null ? null : r.name();
    }

    public long getIdempotencyConflictCount() {
        return idempotencyConflictCount.get();
    }

    /**
     * Point-in-time view of a key's amount layers, read under the
     * bucket lock so the three amounts plus {@code activeTicketCount}
     * form a consistent set (ADR-005 decision 3; {@link PeriodBucket}
     * class comment requires amount reads to hold the lock).
     *
     * <p>Overflow in {@code effective()} is saturated to
     * {@link Long#MAX_VALUE} rather than thrown: an Admin reader must
     * not fail on a bucket whose amount is already quarantined for
     * overflow.
     */
    public record BudgetSnapshot(
            long persistedAmount,
            long pendingAmount,
            long unrecoverablePendingAmount,
            long effectiveSpent,
            long activeTicketCount) {
    }

    /**
     * Returns a lock-consistent snapshot of the given key and period.
     * Creates the bucket if absent; a never-touched key returns zeros.
     */
    public BudgetSnapshot snapshot(String virtualKeyId, String period) {
        PeriodBucket bucket = cache.bucketFor(virtualKeyId, period);
        return bucket.withLock(() -> {
            long effective;
            try {
                effective = bucket.effective();
            } catch (ArithmeticException overflow) {
                effective = Long.MAX_VALUE;
            }
            return new BudgetSnapshot(
                    bucket.persistedAmount(),
                    bucket.pendingAmount(),
                    bucket.unrecoverablePendingAmount(),
                    effective,
                    bucket.activeTicketCount());
        });
    }

    /** Visible for testing: number of tracked requestIds. */
    int trackedTicketCount() {
        return ticketStates.size();
    }

    /** Visible for testing: current ticket state, or null if not tracked. */
    TicketState ticketStateOf(String requestId) {
        return ticketStates.get(requestId);
    }

    /**
     * Number of tickets in PENDING state for the given key. Used by
     * admin responses (ADR-005 decision 12).
     */
    public long countPendingFor(String virtualKeyId) {
        return countStateFor(virtualKeyId, TicketState.PENDING);
    }

    /**
     * Number of tickets in UNRECOVERABLE state for the given key.
     * UNRECOVERABLE entries stay in the map until process exit
     * (ADR-005 decision 8), so the count reflects every queue-overflow
     * since startup.
     */
    public long countUnrecoverableFor(String virtualKeyId) {
        return countStateFor(virtualKeyId, TicketState.UNRECOVERABLE);
    }

    private long countStateFor(String virtualKeyId, TicketState state) {
        if (virtualKeyId == null) {
            return 0;
        }
        return ticketStates.entrySet().stream()
                .filter(e -> e.getValue() == state)
                .filter(e -> virtualKeyId.equals(ticketToKey.get(e.getKey())))
                .count();
    }
}