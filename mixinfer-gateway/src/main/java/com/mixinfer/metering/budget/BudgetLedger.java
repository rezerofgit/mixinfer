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
 * <p>The repository sees a single {@code save(...)} call in both cases; how
 * each {@link SettlementWriteResult} maps to a cache transition is decided
 * here, under the {@link PeriodBucket} lock, so DB write and cache update are
 * one atomic step from the admission reader's point of view
 * (ADR-005 decision 3).
 *
 * <p>The class does not consult the {@link BudgetKeyStateRegistry} during
 * settlement: admission is the enforcer's job. Quarantine triggered by a
 * settlement (idempotency conflict or overflow) sets the key state so that
 * subsequent admissions fail closed; already-admitted requests continue.
 */
@Component
public class BudgetLedger {

    private static final Logger log = LoggerFactory.getLogger(BudgetLedger.class);

    // ---- 修正：依赖接口 BudgetRepository，而非具体类 SqliteBudgetRepository ----
    private final BudgetRepository repository;

    private final BudgetCache cache;
    private final BudgetKeyStateRegistry keyStateRegistry;
    private final PendingSettlementQueue queue;
    private final MixInferProperties.BudgetSettings settings;
    private final MixInferProperties properties;

    private final Object stateLock = new Object();
    private BudgetLedgerState state = BudgetLedgerState.HEALTHY;

    private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
    private final ConcurrentHashMap<String, TicketState> ticketStates = new ConcurrentHashMap<>();
    private final AtomicLong idempotencyConflictCount = new AtomicLong(0);
    /**
     * requestId → virtualKeyId index. Kept alongside {@link #ticketStates}
     * so admin queries can attribute PENDING / UNRECOVERABLE tickets to a
     * key without widening the ticket-state map. The two maps are updated
     * together in every transition path.
     */
    private final ConcurrentHashMap<String, String> ticketToKey = new ConcurrentHashMap<>();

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
     * Rebuilds {@code persistedAmount} for every configured virtual key from
     * the current month's rows (ADR-005 decision 4 recovery rule 2).
     *
     * <p>Load failure transitions the ledger to UNAVAILABLE. It does not
     * prevent the application from starting — admission will refuse budget
     * keys until a restart re-loads successfully.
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
                }
                return;
            }
        }
        log.info("Budget ledger loaded for period={}", period);
    }

    // ---------- settleNew ----------

    /**
     * Normal settlement entry (ADR-005 decision 2).
     *
     * <p>Rejects the call unless the ticket is {@code ACTIVE}. On return the
     * ticket has moved to {@code PERSISTED}, {@code PENDING},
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
                    onPersistenceHealthy();
                    ticketStates.remove(requestId);
                    ticketToKey.remove(requestId);
                }
                case DUPLICATE_IDENTICAL -> {
                    tryDecrementActive(bucket);
                    onPersistenceHealthy();
                    ticketStates.remove(requestId);
                    ticketToKey.remove(requestId);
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
     */
    public boolean retryPending(BudgetTicket ticket, SettlementResult settlement) {
        String requestId = ticket.requestId();

        if (!ticketStates.replace(requestId, TicketState.PENDING, TicketState.SETTLING)) {
            log.error("retryPending rejected: ticket state={} requestId={}",
                    ticketStates.get(requestId), requestId);
            return false;
        }

        PeriodBucket bucket = cache.bucketFor(ticket.virtualKeyId(), ticket.period());
        boolean[] stillPending = {false};
        bucket.withLock(() -> stillPending[0] =
                doRetryPending(ticket, settlement, bucket));
        return stillPending[0];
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
                    onPersistenceHealthy();
                    ticketStates.remove(requestId);
                    ticketToKey.remove(requestId);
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

    private void onPersistenceHealthy() {
        consecutiveFailures.set(0);
        synchronized (stateLock) {
            if (state == BudgetLedgerState.DEGRADED && !hasPendingTickets()) {
                state = BudgetLedgerState.HEALTHY;
            }
        }
    }

    /**
     * Returns true if any ticket is still in PENDING. Using ticketStates
     * instead of the queue size keeps recovery independent of the retry
     * caller: both {@code retryOnce} (which polls before retrying) and
     * direct {@code retryPending} invocations observe the same condition.
     */
    private boolean hasPendingTickets() {
        for (TicketState s : ticketStates.values()) {
            if (s == TicketState.PENDING) {
                return true;
            }
        }
        return false;
    }

    private void onPersistenceFailed(BudgetTicket ticket,
                                     SettlementResult settlement,
                                     PeriodBucket bucket,
                                     String requestId) {
        int failures = consecutiveFailures.incrementAndGet();
        synchronized (stateLock) {
            state = failures >= settings.getPersistenceFailureThreshold()
                    ? BudgetLedgerState.UNAVAILABLE
                    : BudgetLedgerState.DEGRADED;
        }

        boolean enqueued = queue.offer(ticket, settlement);
        Long cost = settlement.costMicrocents();
        if (enqueued) {
            if (cost != null) {
                bucket.applyPending(cost);
            }
            ticketStates.put(requestId, TicketState.PENDING);
        } else {
            if (cost != null) {
                bucket.applyUnrecoverable(cost);
            }
            tryDecrementActive(bucket);
            ticketStates.put(requestId, TicketState.UNRECOVERABLE);
            synchronized (stateLock) {
                state = BudgetLedgerState.UNAVAILABLE;
            }
            log.error("Pending queue full; unrecoverable settlement requestId={}", requestId);
        }
    }

    private void onRetryPersistenceFailed(String requestId) {
        int failures = consecutiveFailures.incrementAndGet();
        synchronized (stateLock) {
            state = failures >= settings.getPersistenceFailureThreshold()
                    ? BudgetLedgerState.UNAVAILABLE
                    : BudgetLedgerState.DEGRADED;
        }
        ticketStates.replace(requestId, TicketState.SETTLING, TicketState.PENDING);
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

    // ---------- read accessors for enforcer / admin ----------

    public BudgetLedgerState getState() {
        return state;
    }

    public long getIdempotencyConflictCount() {
        return idempotencyConflictCount.get();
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
     * admin responses (ADR-005 decision 12). O(tracked tickets), which
     * is bounded by in-flight requests plus unresolved retries.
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