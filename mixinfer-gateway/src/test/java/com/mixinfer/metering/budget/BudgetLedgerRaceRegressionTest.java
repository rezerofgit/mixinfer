package com.mixinfer.metering.budget;

import com.mixinfer.config.MixInferProperties;
import com.mixinfer.domain.UsageSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Regression tests for two race conditions found during V0.4.1 release
 * review:
 *
 * <ul>
 *   <li>The ledger must not recover HEALTHY while a settlement that just
 *       transitioned from SETTLING to PENDING is present, even if a
 *       concurrent success on another key attempts recovery.</li>
 *   <li>An unexpected RuntimeException from retryPending must restore
 *       the ticket SETTLING -> PENDING, otherwise the retry task's
 *       re-enqueue is wasted and the settlement is stranded.</li>
 * </ul>
 */
class BudgetLedgerRaceRegressionTest {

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
        properties.getBudget().setPersistenceFailureThreshold(100);
        queue = new PendingSettlementQueue(properties);
        ledger = new BudgetLedger(repository, cache, keyStateRegistry, queue, properties);
        ledger.loadFromDatabase();
    }

    // ---------- regression 1 ----------

    @Test
    void degraded_does_not_recover_to_healthy_while_a_pending_ticket_exists() {
        // A fails on a different key; state becomes DEGRADED and the ticket
        // is PENDING.
        when(repository.save(any())).thenReturn(SettlementWriteResult.PERSISTENCE_FAILED);
        ledger.settleNew(ticket("r1", "vk-a"), result(100L));

        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.DEGRADED);
        assertThat(ledger.ticketStateOf("r1")).isEqualTo(TicketState.PENDING);
        assertThat(queue.size()).isEqualTo(1);

        // B succeeds on another key. Before the fix, onPersistenceHealthy
        // could miss the PENDING ticket because the put(PENDING) in
        // onPersistenceFailed had not yet executed when the state was
        // flipped to DEGRADED.
        when(repository.save(any())).thenReturn(SettlementWriteResult.INSERTED);
        ledger.settleNew(ticket("r2", "vk-b"), result(50L));

        // A is still pending; the state must remain DEGRADED.
        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.DEGRADED);
        assertThat(ledger.ticketStateOf("r1")).isEqualTo(TicketState.PENDING);
        assertThat(queue.size()).isEqualTo(1);
    }

    @Test
    void retry_completion_is_the_only_path_that_recovers_healthy() {
        when(repository.save(any()))
                .thenReturn(SettlementWriteResult.PERSISTENCE_FAILED)
                .thenReturn(SettlementWriteResult.INSERTED);

        BudgetTicket t = ticket("r1", "vk-a");
        SettlementResult s = result(100L);
        ledger.settleNew(t, s);
        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.DEGRADED);

        // A concurrent success on another key does not recover while r1
        // is still pending.
        when(repository.save(any())).thenReturn(SettlementWriteResult.INSERTED);
        ledger.settleNew(ticket("r2", "vk-b"), result(50L));
        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.DEGRADED);

        // Only when r1 itself completes does the ledger recover.
        when(repository.save(any())).thenReturn(SettlementWriteResult.INSERTED);
        boolean remains = ledger.retryPending(t, s);
        assertThat(remains).isFalse();
        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.HEALTHY);
        assertThat(ledger.getUnavailableReason()).isNull();
    }

    // ---------- regression 2 ----------

    @Test
    void retry_pending_unexpected_exception_restores_settling_to_pending() {
        when(repository.save(any()))
                .thenReturn(SettlementWriteResult.PERSISTENCE_FAILED)
                .thenThrow(new RuntimeException("unexpected save failure"));

        BudgetTicket t = ticket("r1", "vk-a");
        SettlementResult s = result(100L);
        ledger.settleNew(t, s);
        assertThat(ledger.ticketStateOf("r1")).isEqualTo(TicketState.PENDING);

        assertThatThrownBy(() -> ledger.retryPending(t, s))
                .isInstanceOf(RuntimeException.class)
                .hasMessage("unexpected save failure");

        // Restored to PENDING so a subsequent retry can make progress.
        assertThat(ledger.ticketStateOf("r1")).isEqualTo(TicketState.PENDING);
    }

    @Test
    void retry_pending_unexpected_exception_can_be_retried_successfully() {
        when(repository.save(any()))
                .thenReturn(SettlementWriteResult.PERSISTENCE_FAILED)
                .thenThrow(new RuntimeException("transient failure"))
                .thenReturn(SettlementWriteResult.INSERTED);

        BudgetTicket t = ticket("r1", "vk-a");
        SettlementResult s = result(100L);
        ledger.settleNew(t, s);

        assertThatThrownBy(() -> ledger.retryPending(t, s))
                .isInstanceOf(RuntimeException.class);

        // After the failure, the next retry sees PENDING and succeeds.
        boolean remains = ledger.retryPending(t, s);
        assertThat(remains).isFalse();
        assertThat(ledger.ticketStateOf("r1")).isNull();

        PeriodBucket bucket = cache.bucketFor("vk-a", "2026-11");
        assertThat(bucket.persistedAmount()).isEqualTo(100L);
        assertThat(bucket.pendingAmount()).isZero();
    }

    private BudgetTicket ticket(String requestId, String vkId) {
        return new BudgetTicket(requestId, vkId, "2026-11", "bv1");
    }

    private SettlementResult result(Long cost) {
        return new SettlementResult(cost, "pv1",
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL);
    }
}