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
 * P1-2: PERSISTENCE_FAILURES-induced UNAVAILABLE auto-recovers once
 * pending is drained and DB writes succeed again (ADR-005 decision 4
 * recovery rule 1).
 */
class BudgetLedgerUnavailableRecoveryTest {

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
        properties.getBudget().setPendingQueueCapacity(10);
        properties.getBudget().setPersistenceFailureThreshold(2);
        queue = new PendingSettlementQueue(properties);
        ledger = new BudgetLedger(repository, cache, keyStateRegistry, queue, properties);
        ledger.loadFromDatabase();
    }

    @Test
    void unavailable_from_failures_recovers_after_pending_drained() {
        // Three PERSISTENCE_FAILED results push failures past the
        // threshold of 2 and transition to UNAVAILABLE.
        when(repository.save(any())).thenReturn(SettlementWriteResult.PERSISTENCE_FAILED);

        BudgetTicket t1 = ticket("r1");
        BudgetTicket t2 = ticket("r2");
        ledger.settleNew(t1, result(100L));
        ledger.settleNew(t2, result(100L));

        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.UNAVAILABLE);
        assertThat(ledger.getUnavailableReason()).isEqualTo("PERSISTENCE_FAILURES");
        assertThat(queue.size()).isEqualTo(2);

        // DB comes back; both retries succeed.
        when(repository.save(any())).thenReturn(SettlementWriteResult.INSERTED);

        boolean remains = ledger.retryPending(t1, result(100L));
        assertThat(remains).isFalse();
        // One pending ticket still remains (r2), so the ledger must not
        // yet recover.
        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.UNAVAILABLE);

        remains = ledger.retryPending(t2, result(100L));
        assertThat(remains).isFalse();
        // Last pending cleared; the ledger auto-recovers.
        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.HEALTHY);
        assertThat(ledger.getUnavailableReason()).isNull();
    }

    @Test
    void queue_overflow_does_not_auto_recover() {
        // Force QUEUE_OVERFLOW: capacity is 10, so pushing 11 failures
        // spills the 11th.
        MixInferProperties small = new MixInferProperties();
        small.getBudget().setPendingQueueCapacity(1);
        small.getBudget().setPersistenceFailureThreshold(100);
        PendingSettlementQueue smallQueue = new PendingSettlementQueue(small);
        BudgetLedger smallLedger = new BudgetLedger(
                repository, cache, keyStateRegistry, smallQueue, small);

        when(repository.save(any())).thenReturn(SettlementWriteResult.PERSISTENCE_FAILED);

        smallLedger.settleNew(ticket("a1"), result(100L));   // pending
        smallLedger.settleNew(ticket("a2"), result(100L));   // overflow

        assertThat(smallLedger.getState()).isEqualTo(BudgetLedgerState.UNAVAILABLE);
        assertThat(smallLedger.getUnavailableReason()).isEqualTo("QUEUE_OVERFLOW");

        // Drain the in-queue entry.
        when(repository.save(any())).thenReturn(SettlementWriteResult.INSERTED);
        PendingSettlementQueue.PendingSettlement pending = smallQueue.poll();
        assertThat(pending).isNotNull();
        smallLedger.retryPending(pending.ticket(), pending.settlement());

        // Even with the queue empty, QUEUE_OVERFLOW is sticky — the
        // unrecoverable amount is not in the queue.
        assertThat(smallLedger.getState()).isEqualTo(BudgetLedgerState.UNAVAILABLE);
        assertThat(smallLedger.getUnavailableReason()).isEqualTo("QUEUE_OVERFLOW");
    }

    private BudgetTicket ticket(String requestId) {
        return new BudgetTicket(requestId, "vk-a", BudgetPeriod.current(), "bv1");
    }

    private SettlementResult result(Long cost) {
        return new SettlementResult(cost, "pv1",
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL);
    }
}