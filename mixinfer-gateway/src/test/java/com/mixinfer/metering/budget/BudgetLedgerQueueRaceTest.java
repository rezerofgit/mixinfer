package com.mixinfer.metering.budget;

import com.mixinfer.config.MixInferProperties;
import com.mixinfer.domain.UsageSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P1-3: the retry queue and the ticket-state map must stay consistent
 * even when a settlement is enqueued while a retry task is draining.
 *
 * <ul>
 *   <li>The ticket must be PENDING by the time the queue element is
 *       visible; otherwise the retry task can poll it, see SETTLING,
 *       reject it, and lose the element.</li>
 *   <li>If the retry task cannot re-enqueue a still-pending element,
 *       the ticket must become UNRECOVERABLE, not remain PENDING while
 *       absent from the queue.</li>
 * </ul>
 */
class BudgetLedgerQueueRaceTest {

    BudgetRepository repository;
    BudgetCache cache;
    BudgetKeyStateRegistry keyStateRegistry;
    MixInferProperties properties;

    @BeforeEach
    void setUp() {
        repository = mock(BudgetRepository.class);
        cache = new BudgetCache();
        keyStateRegistry = new BudgetKeyStateRegistry();
        properties = new MixInferProperties();
        properties.getBudget().setPendingQueueCapacity(10);
        properties.getBudget().setPersistenceFailureThreshold(100);
    }

    // ---------- ordering guarantee ----------

    @Test
    void ticket_is_pending_before_queue_element_is_visible() {
        AtomicReference<TicketState> stateAtOffer = new AtomicReference<>();
        PendingSettlementQueue spyQueue = mock(PendingSettlementQueue.class);
        when(spyQueue.offer(any(), any())).thenAnswer(inv -> {
            BudgetTicket t = inv.getArgument(0);
            // If the retry task polls at this instant, it would see
            // whatever ledger.ticketStateOf reports right now.
            stateAtOffer.set(currentLedger.ticketStateOf(t.requestId()));
            return true;
        });

        BudgetLedger ledger = new BudgetLedger(
                repository, cache, keyStateRegistry, spyQueue, properties);
        currentLedger = ledger;
        when(repository.save(any())).thenReturn(SettlementWriteResult.PERSISTENCE_FAILED);

        BudgetTicket t = new BudgetTicket("r1", "vk-a", "2026-11", "bv1");
        ledger.settleNew(t, result(100L));

        // The retry task, had it polled at offer time, would have seen
        // PENDING. This is the ordering fix for the first race.
        assertThat(stateAtOffer.get()).isEqualTo(TicketState.PENDING);
    }

    /** Visible to the mock answer; set before settleNew runs. */
    private BudgetLedger currentLedger;

    // ---------- offer failure rollback ----------

    @Test
    void offer_failure_rolls_back_to_unrecoverable() {
        PendingSettlementQueue mockQueue = mock(PendingSettlementQueue.class);
        when(mockQueue.offer(any(), any())).thenReturn(false);

        BudgetLedger ledger = new BudgetLedger(
                repository, cache, keyStateRegistry, mockQueue, properties);
        when(repository.save(any())).thenReturn(SettlementWriteResult.PERSISTENCE_FAILED);

        BudgetTicket t = new BudgetTicket("r1", "vk-a", "2026-11", "bv1");
        ledger.settleNew(t, result(100L));

        assertThat(ledger.ticketStateOf("r1")).isEqualTo(TicketState.UNRECOVERABLE);

        PeriodBucket bucket = cache.bucketFor("vk-a", "2026-11");
        assertThat(bucket.pendingAmount()).isZero();
        assertThat(bucket.unrecoverablePendingAmount()).isEqualTo(100L);
        assertThat(bucket.withLock(bucket::effective)).isEqualTo(100L);

        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.UNAVAILABLE);
        assertThat(ledger.getUnavailableReason()).isEqualTo("QUEUE_OVERFLOW");
    }

    // ---------- retry re-enqueue failure ----------

    @Test
    void retry_reenqueue_failure_via_mark_unrecoverable() {
        PendingSettlementQueue realQueue = new PendingSettlementQueue(properties);
        BudgetLedger ledger = new BudgetLedger(
                repository, cache, keyStateRegistry, realQueue, properties);
        when(repository.save(any())).thenReturn(SettlementWriteResult.PERSISTENCE_FAILED);

        BudgetTicket t = new BudgetTicket("r1", "vk-a", "2026-11", "bv1");
        ledger.settleNew(t, result(100L));
        assertThat(ledger.ticketStateOf("r1")).isEqualTo(TicketState.PENDING);

        // Simulate the retry task draining then failing to re-enqueue.
        ledger.markUnrecoverable(t, result(100L));

        assertThat(ledger.ticketStateOf("r1")).isEqualTo(TicketState.UNRECOVERABLE);
        PeriodBucket bucket = cache.bucketFor("vk-a", "2026-11");
        assertThat(bucket.pendingAmount()).isZero();
        assertThat(bucket.unrecoverablePendingAmount()).isEqualTo(100L);
        assertThat(ledger.getUnavailableReason()).isEqualTo("QUEUE_OVERFLOW");
    }

    @Test
    void mark_unrecoverable_is_a_noop_when_ticket_not_pending() {
        PendingSettlementQueue realQueue = new PendingSettlementQueue(properties);
        BudgetLedger ledger = new BudgetLedger(
                repository, cache, keyStateRegistry, realQueue, properties);
        when(repository.save(any())).thenReturn(SettlementWriteResult.INSERTED);

        BudgetTicket t = new BudgetTicket("r1", "vk-a", "2026-11", "bv1");
        ledger.settleNew(t, result(100L));   // PERSISTED, removed

        // Calling markUnrecoverable after terminal state does nothing.
        ledger.markUnrecoverable(t, result(100L));

        PeriodBucket bucket = cache.bucketFor("vk-a", "2026-11");
        assertThat(bucket.persistedAmount()).isEqualTo(100L);
        assertThat(bucket.unrecoverablePendingAmount()).isZero();
    }

    private SettlementResult result(Long cost) {
        return new SettlementResult(cost, "pv1",
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL);
    }
}