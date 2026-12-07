package com.mixinfer.metering.budget;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Periodic retry for pending settlements (ADR-005 decision 5).
 *
 * <p>Drains the queue once per tick. A settlement that fails persistence
 * again is placed at the tail for the next tick — the ledger's
 * {@link BudgetLedger#retryPending} handles the bucket-lock update and the
 * ticket-state transition; this task only schedules.
 *
 * <p>Runs on the same scheduler as {@code RateLimiterCleanupTask}. Fixed
 * 10s delay is a V0.4.1 floor; exponential backoff is a later refinement
 * and does not change the semantic contract.
 */
@Component
public class PendingSettlementRetryTask {

    private static final Logger log = LoggerFactory.getLogger(PendingSettlementRetryTask.class);

    private final PendingSettlementQueue queue;
    private final BudgetLedger ledger;

    public PendingSettlementRetryTask(PendingSettlementQueue queue, BudgetLedger ledger) {
        this.queue = queue;
        this.ledger = ledger;
    }

    @Scheduled(fixedDelayString = "PT10S")
    public void retryOnce() {
        List<PendingSettlementQueue.PendingSettlement> stillPending = new ArrayList<>();
        PendingSettlementQueue.PendingSettlement next;
        while ((next = queue.poll()) != null) {
            try {
                boolean remains = ledger.retryPending(next.ticket(), next.settlement());
                if (remains) {
                    stillPending.add(next);
                }
            } catch (RuntimeException e) {
                log.error("Retry task failed unexpectedly requestId={}",
                        next.ticket().requestId(), e);
                stillPending.add(next);
            }
        }
        for (PendingSettlementQueue.PendingSettlement p : stillPending) {
            if (!queue.offer(p.ticket(), p.settlement())) {
                // Queue was refilled by new settlements during the drain.
                // The ticket is still PENDING and the pending amount is
                // still in the bucket, but no queue element exists to
                // drive a retry. Transition to UNRECOVERABLE so the
                // ledger reports QUEUE_OVERFLOW rather than silently
                // stranding the amount.
                ledger.markUnrecoverable(p.ticket(), p.settlement());
            }
        }
    }
}