package com.mixinfer.metering.budget;

import com.mixinfer.auth.VirtualKey;
import com.mixinfer.auth.VirtualKeyRegistry;
import com.mixinfer.config.MixInferProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Budget admission gate (ADR-005 decisions 4, 6, 7, 10, 11).
 *
 * <p>Reads the current period's effective amount, compares to the key's
 * configured limit, and produces a {@link BudgetTicket} on success.
 * Settlement recording is separated into
 * {@link #recordSettlementSafely(BudgetTicket, SettlementResult)} so the
 * request path can call it in a finally block without risking the client
 * response.
 *
 * <p>Keys without a budget bypass the guard entirely and receive
 * {@code Allowed(null)}. This preserves V0.4 behavior for unconfigured
 * keys (ADR-005 decision 4 rule 6).
 *
 * <p>The active ticket counter is incremented here on admission and
 * decremented by {@link BudgetLedger} at terminal states (ADR-005
 * decision 8). Because test code may call the ledger directly without
 * going through the enforcer, the ledger's decrement is tolerant of a
 * zero counter.
 */
@Component
public class BudgetEnforcer {

    private static final Logger log = LoggerFactory.getLogger(BudgetEnforcer.class);

    private final VirtualKeyRegistry virtualKeyRegistry;
    private final BudgetCache cache;
    private final BudgetKeyStateRegistry keyStateRegistry;
    private final BudgetLedger ledger;
    private final MixInferProperties.BudgetSettings settings;
    private final Clock clock;

    @Autowired
    public BudgetEnforcer(VirtualKeyRegistry virtualKeyRegistry,
                          BudgetCache cache,
                          BudgetKeyStateRegistry keyStateRegistry,
                          BudgetLedger ledger,
                          MixInferProperties properties) {
        this(virtualKeyRegistry, cache, keyStateRegistry, ledger,
                properties.getBudget(), Clock.systemUTC());
    }

    /** Visible for testing. */
    BudgetEnforcer(VirtualKeyRegistry virtualKeyRegistry,
                   BudgetCache cache,
                   BudgetKeyStateRegistry keyStateRegistry,
                   BudgetLedger ledger,
                   MixInferProperties.BudgetSettings settings,
                   Clock clock) {
        this.virtualKeyRegistry = virtualKeyRegistry;
        this.cache = cache;
        this.keyStateRegistry = keyStateRegistry;
        this.ledger = ledger;
        this.settings = settings;
        this.clock = clock;
    }

    @PostConstruct
    void validateConfig() {
        if (settings.getPendingQueueCapacity() <= 0) {
            throw new IllegalStateException(
                    "mixinfer.budget.pending-queue-capacity must be positive, got "
                            + settings.getPendingQueueCapacity());
        }
        if (settings.getPersistenceFailureThreshold() <= 0) {
            throw new IllegalStateException(
                    "mixinfer.budget.persistence-failure-threshold must be positive, got "
                            + settings.getPersistenceFailureThreshold());
        }
    }

    /**
     * Checks whether a request from {@code virtualKeyId} may proceed.
     *
     * <p><b>Single critical section.</b> Reading {@code effective},
     * comparing against the budget, creating the {@link BudgetTicket},
     * and incrementing the active counter all happen under one bucket
     * lock acquisition (ADR-005 decision 3). Splitting them would allow
     * a concurrent settlement to complete between the read and the
     * increment, so the current request would be admitted based on a
     * stale effective amount even though the newer amount is already
     * visible to subsequent requests.
     *
     * <p>The lock does not cover the upstream LLM call — soft-budget
     * concurrent overspend semantics (ADR-005 decision 7) are unchanged.
     *
     * <p>Overflow in {@code effective()} is caught here and turned into
     * an Unavailable decision with per-key quarantine (ADR-005
     * decision 4), not propagated to the client.
     */
    public BudgetDecision check(String virtualKeyId, String requestId) {
        VirtualKey vk = virtualKeyRegistry.findById(virtualKeyId).orElse(null);
        if (vk == null || vk.getBudget() == null) {
            return new BudgetDecision.Allowed(null);
        }

        if (keyStateRegistry.stateOf(virtualKeyId) == BudgetKeyState.QUARANTINED) {
            return new BudgetDecision.Unavailable(
                    "budget key quarantined; manual diagnosis and restart required");
        }

        BudgetLedgerState state = ledger.getState();
        if (state == BudgetLedgerState.UNAVAILABLE) {
            return new BudgetDecision.Unavailable("budget ledger unavailable");
        }
        if (state == BudgetLedgerState.DEGRADED
                && settings.getDegradedMode() == MixInferProperties.BudgetSettings.DegradedMode.STRICT) {
            return new BudgetDecision.Unavailable(
                    "budget ledger degraded and strict mode is enabled");
        }

        String period = BudgetPeriod.of(clock.instant());
        PeriodBucket bucket = cache.bucketFor(virtualKeyId, period);

        return bucket.withLock(() -> {
            long effective;
            try {
                effective = bucket.effective();
            } catch (ArithmeticException overflow) {
                keyStateRegistry.quarantine(virtualKeyId);
                log.error("Amount overflow during admission vk={} period={}",
                        virtualKeyId, period);
                return new BudgetDecision.Unavailable("amount overflow");
            }

            long budgetAmount = vk.getBudget().microcentsPerMonth();
            if (effective >= budgetAmount) {
                return new BudgetDecision.Exceeded(
                        budgetAmount, effective, period, computeRetryAfter(period));
            }

            BudgetTicket ticket = new BudgetTicket(
                    requestId, virtualKeyId, period, vk.getBudget().version());
            bucket.incrementActive();
            return new BudgetDecision.Allowed(ticket);
        });
    }

    /**
     * Records the settlement for a request admitted with {@code ticket}.
     *
     * <p>No-op when {@code ticket} is null (the key has no budget).
     * Never throws: budget settlement must not affect the client response
     * (ADR-005 decision 8).
     */
    public void recordSettlementSafely(BudgetTicket ticket, SettlementResult settlement) {
        if (ticket == null) {
            return;
        }
        try {
            ledger.settleNew(ticket, settlement);
        } catch (RuntimeException e) {
            log.error("Budget settlement failed requestId={}",
                    ticket.requestId(), e);
        }
    }

    private Duration computeRetryAfter(String period) {
        Instant now = clock.instant();
        Instant next = BudgetPeriod.startOfNextMonth(period);
        long millis = Math.max(next.toEpochMilli() - now.toEpochMilli(), 1000L);
        long seconds = (millis + 999L) / 1000L;
        return Duration.ofSeconds(seconds);
    }
}