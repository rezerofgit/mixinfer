package com.mixinfer.metering.budget;

import com.mixinfer.config.MixInferProperties;
import com.mixinfer.domain.UsageSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P1-2 addendum: QUEUE_OVERFLOW is a sticky failure state. A subsequent
 * PERSISTENCE_FAILURES on a retry must not overwrite the reason, so a
 * later successful drain does not silently mark the ledger HEALTHY while
 * unrecoverablePendingAmount is still non-zero.
 */
class BudgetLedgerQueueOverflowStickyTest {

    BudgetRepository repository;
    BudgetCache cache;
    BudgetKeyStateRegistry keyStateRegistry;
    PendingSettlementQueue queue;
    MixInferProperties properties;
    BudgetLedger ledger;

    @BeforeEach
    void setUp() {
        repository = mock(BudgetRepository.class);
        cache = new BudgetCache();
        keyStateRegistry = new BudgetKeyStateRegistry();
        properties = new MixInferProperties();
        properties.getBudget().setPendingQueueCapacity(1);
        properties.getBudget().setPersistenceFailureThreshold(100);
        queue = new PendingSettlementQueue(properties);
        ledger = new BudgetLedger(repository, cache, keyStateRegistry, queue, properties);
        ledger.loadFromDatabase();
    }

    @Test
    void queue_overflow_overrides_persistence_failures() {
        when(repository.save(any())).thenReturn(SettlementWriteResult.PERSISTENCE_FAILED);

        // Fill and overflow the queue.
        ledger.settleNew(ticket("r1"), result(100L));   // enqueued
        ledger.settleNew(ticket("r2"), result(100L));   // overflow

        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.UNAVAILABLE);
        assertThat(ledger.getUnavailableReason()).isEqualTo("QUEUE_OVERFLOW");
    }

    @Test
    void subsequent_persistence_failure_does_not_overwrite_overflow() {
        when(repository.save(any())).thenReturn(SettlementWriteResult.PERSISTENCE_FAILED);

        // Trigger QUEUE_OVERFLOW.
        ledger.settleNew(ticket("r1"), result(100L));
        ledger.settleNew(ticket("r2"), result(100L));
        assertThat(ledger.getUnavailableReason()).isEqualTo("QUEUE_OVERFLOW");

        // The remaining in-queue entry retries and fails again.
        PendingSettlementQueue.PendingSettlement pending = queue.poll();
        assertThat(pending).isNotNull();
        ledger.retryPending(pending.ticket(), pending.settlement());

        // PERSISTENCE_FAILURES is a lower-severity reason; it must not
        // overwrite QUEUE_OVERFLOW.
        assertThat(ledger.getUnavailableReason()).isEqualTo("QUEUE_OVERFLOW");
    }

    @Test
    void overflow_bucket_amount_matches_queue_and_unrecoverable() {
        when(repository.save(any())).thenReturn(SettlementWriteResult.PERSISTENCE_FAILED);

        ledger.settleNew(ticket("r1"), result(100L));   // pending 100
        ledger.settleNew(ticket("r2"), result(100L));   // unrecoverable 100

        PeriodBucket bucket = cache.bucketFor("vk-a", BudgetPeriod.current());
        assertThat(bucket.pendingAmount()).isEqualTo(100L);
        assertThat(bucket.unrecoverablePendingAmount()).isEqualTo(100L);
        assertThat(bucket.withLock(bucket::effective)).isEqualTo(200L);
    }

    private BudgetTicket ticket(String requestId) {
        return new BudgetTicket(requestId, "vk-a", BudgetPeriod.current(), "bv1");
    }

    private SettlementResult result(Long cost) {
        return new SettlementResult(cost, "pv1",
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL);
    }
}