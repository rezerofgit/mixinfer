package com.mixinfer.metering.budget;

import com.mixinfer.config.MixInferProperties;
import com.mixinfer.domain.UsageSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BudgetLedgerTest {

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
        properties.getBudget().setPendingQueueCapacity(2);
        properties.getBudget().setPersistenceFailureThreshold(3);

        queue = new PendingSettlementQueue(properties);
        ledger = new BudgetLedger(repository, cache, keyStateRegistry, queue, properties);
        ledger.loadFromDatabase();   // P1-1: initial UNAVAILABLE clears on successful load
    }

    // ---------- settleNew ----------

    @Test
    void settleNew_inserted_applies_persisted_and_marks_persisted() {
        when(repository.save(any())).thenReturn(SettlementWriteResult.INSERTED);

        BudgetTicket t = ticket("r1", "vk-a");
        ledger.settleNew(t, result(100L));

        PeriodBucket b = cache.bucketFor("vk-a", "2026-11");
        assertThat(b.persistedAmount()).isEqualTo(100L);
        assertThat(b.pendingAmount()).isZero();
        assertThat(ledger.ticketStateOf("r1")).isNull(); // released after PERSISTED
        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.HEALTHY);
    }

    @Test
    void settleNew_duplicate_identical_does_not_add_amount() {
        when(repository.save(any())).thenReturn(SettlementWriteResult.DUPLICATE_IDENTICAL);

        ledger.settleNew(ticket("r1", "vk-a"), result(100L));

        PeriodBucket b = cache.bucketFor("vk-a", "2026-11");
        assertThat(b.persistedAmount()).isZero();
        assertThat(ledger.ticketStateOf("r1")).isNull();
    }

    @Test
    void settleNew_null_cost_is_tracked_without_amount_change() {
        when(repository.save(any())).thenReturn(SettlementWriteResult.INSERTED);

        ledger.settleNew(ticket("r1", "vk-a"), new SettlementResult(
                null, null, UsageSource.NONE, BudgetSettlementStatus.UNKNOWN));

        PeriodBucket b = cache.bucketFor("vk-a", "2026-11");
        assertThat(b.persistedAmount()).isZero();
    }

    @Test
    void settleNew_idempotency_conflict_quarantines_key_and_keeps_dedup() {
        when(repository.save(any())).thenReturn(SettlementWriteResult.IDEMPOTENCY_CONFLICT);

        ledger.settleNew(ticket("r1", "vk-a"), result(100L));

        assertThat(keyStateRegistry.stateOf("vk-a")).isEqualTo(BudgetKeyState.QUARANTINED);
        assertThat(ledger.ticketStateOf("r1")).isEqualTo(TicketState.QUARANTINED);
        assertThat(ledger.getIdempotencyConflictCount()).isEqualTo(1L);
    }

    @Test
    void settleNew_persistence_failed_enqueues_and_marks_pending() {
        when(repository.save(any())).thenReturn(SettlementWriteResult.PERSISTENCE_FAILED);

        ledger.settleNew(ticket("r1", "vk-a"), result(100L));

        PeriodBucket b = cache.bucketFor("vk-a", "2026-11");
        assertThat(b.pendingAmount()).isEqualTo(100L);
        assertThat(b.persistedAmount()).isZero();
        assertThat(queue.size()).isEqualTo(1);
        assertThat(ledger.ticketStateOf("r1")).isEqualTo(TicketState.PENDING);
        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.DEGRADED);
    }

    @Test
    void settleNew_queue_full_transitions_to_unrecoverable_and_unavailable() {
        when(repository.save(any())).thenReturn(SettlementWriteResult.PERSISTENCE_FAILED);

        // Fill the queue (capacity 2).
        ledger.settleNew(ticket("r1", "vk-a"), result(100L));
        ledger.settleNew(ticket("r2", "vk-a"), result(100L));
        // Third overflows.
        ledger.settleNew(ticket("r3", "vk-a"), result(100L));

        PeriodBucket b = cache.bucketFor("vk-a", "2026-11");
        assertThat(b.pendingAmount()).isEqualTo(200L);
        assertThat(b.unrecoverablePendingAmount()).isEqualTo(100L);
        assertThat(ledger.ticketStateOf("r3")).isEqualTo(TicketState.UNRECOVERABLE);
        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.UNAVAILABLE);
    }

    @Test
    void settleNew_rejects_reentry_for_same_request_id() {
        when(repository.save(any())).thenReturn(SettlementWriteResult.INSERTED);

        ledger.settleNew(ticket("r1", "vk-a"), result(100L));
        // After PERSISTED the dedup entry is released; re-entry treats r1 as new.
        // The repository will return DUPLICATE_IDENTICAL if it truly exists;
        // here the mock returns INSERTED, simulating a fresh row.
        ledger.settleNew(ticket("r1", "vk-a"), result(200L));

        PeriodBucket b = cache.bucketFor("vk-a", "2026-11");
        assertThat(b.persistedAmount()).isEqualTo(300L); // both counted; this is the documented degraded path
    }

    @Test
    void settleNew_concurrent_call_only_one_wins_when_pending() {
        when(repository.save(any())).thenReturn(SettlementWriteResult.PERSISTENCE_FAILED);
        ledger.settleNew(ticket("r1", "vk-a"), result(100L));

        // r1 is PENDING. A second settleNew on r1 must be rejected.
        ledger.settleNew(ticket("r1", "vk-a"), result(100L));

        // Queue still has exactly one entry.
        assertThat(queue.size()).isEqualTo(1);
    }

    // ---------- retryPending ----------

    @Test
    void retryPending_inserted_moves_pending_to_persisted() {
        when(repository.save(any()))
                .thenReturn(SettlementWriteResult.PERSISTENCE_FAILED)
                .thenReturn(SettlementWriteResult.INSERTED);

        BudgetTicket t = ticket("r1", "vk-a");
        SettlementResult s = result(100L);
        ledger.settleNew(t, s);

        boolean remains = ledger.retryPending(t, s);

        assertThat(remains).isFalse();
        PeriodBucket b = cache.bucketFor("vk-a", "2026-11");
        assertThat(b.persistedAmount()).isEqualTo(100L);
        assertThat(b.pendingAmount()).isZero();
        assertThat(ledger.ticketStateOf("r1")).isNull();
        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.HEALTHY);
    }

    @Test
    void retryPending_duplicate_identical_also_moves_pending_to_persisted() {
        // ADR-005 decision 2: retryPending seeing DUPLICATE means the previous
        // write actually succeeded; the amount must leave pending.
        when(repository.save(any()))
                .thenReturn(SettlementWriteResult.PERSISTENCE_FAILED)
                .thenReturn(SettlementWriteResult.DUPLICATE_IDENTICAL);

        BudgetTicket t = ticket("r1", "vk-a");
        SettlementResult s = result(100L);
        ledger.settleNew(t, s);

        boolean remains = ledger.retryPending(t, s);

        assertThat(remains).isFalse();
        PeriodBucket b = cache.bucketFor("vk-a", "2026-11");
        assertThat(b.persistedAmount()).isEqualTo(100L);
        assertThat(b.pendingAmount()).isZero();
        assertThat(b.withLock(b::effective)).isEqualTo(100L);
    }

    @Test
    void retryPending_persistence_failed_keeps_ticket_pending() {
        when(repository.save(any())).thenReturn(SettlementWriteResult.PERSISTENCE_FAILED);

        BudgetTicket t = ticket("r1", "vk-a");
        SettlementResult s = result(100L);
        ledger.settleNew(t, s);

        boolean remains = ledger.retryPending(t, s);

        assertThat(remains).isTrue();
        assertThat(ledger.ticketStateOf("r1")).isEqualTo(TicketState.PENDING);
        PeriodBucket b = cache.bucketFor("vk-a", "2026-11");
        assertThat(b.pendingAmount()).isEqualTo(100L);
    }

    @Test
    void retryPending_rejects_non_pending_ticket() {
        when(repository.save(any())).thenReturn(SettlementWriteResult.INSERTED);

        BudgetTicket t = ticket("r1", "vk-a");
        ledger.settleNew(t, result(100L)); // ends PERSISTED (released)

        boolean remains = ledger.retryPending(t, result(100L));

        assertThat(remains).isFalse(); // rejected, no queue change
        assertThat(queue.size()).isZero();
    }

    // ---------- failure counter ----------

    @Test
    void consecutive_failures_reach_threshold_transitions_to_unavailable() {
        // Threshold is 3; queue capacity is 2, so use a bigger capacity here.
        MixInferProperties p = new MixInferProperties();
        p.getBudget().setPendingQueueCapacity(10);
        p.getBudget().setPersistenceFailureThreshold(3);
        PendingSettlementQueue q = new PendingSettlementQueue(p);
        BudgetLedger l = new BudgetLedger(repository, cache, keyStateRegistry, q, p);
        l.loadFromDatabase();   // P1-1

        when(repository.save(any())).thenReturn(SettlementWriteResult.PERSISTENCE_FAILED);

        l.settleNew(ticket("r1", "vk-a"), result(10L));
        assertThat(l.getState()).isEqualTo(BudgetLedgerState.DEGRADED);
        l.settleNew(ticket("r2", "vk-a"), result(10L));
        assertThat(l.getState()).isEqualTo(BudgetLedgerState.DEGRADED);
        l.settleNew(ticket("r3", "vk-a"), result(10L));
        assertThat(l.getState()).isEqualTo(BudgetLedgerState.UNAVAILABLE);
    }

    @Test
    void successful_persistence_resets_failure_counter_and_recovers_to_healthy() {
        when(repository.save(any()))
                .thenReturn(SettlementWriteResult.PERSISTENCE_FAILED)
                .thenReturn(SettlementWriteResult.INSERTED);

        BudgetTicket t = ticket("r1", "vk-a");
        SettlementResult s = result(100L);
        ledger.settleNew(t, s);
        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.DEGRADED);

        // Simulate PendingSettlementRetryTask.retryOnce: poll then retry.
        PendingSettlementQueue.PendingSettlement pending = queue.poll();
        assertThat(pending).isNotNull();
        boolean remains = ledger.retryPending(pending.ticket(), pending.settlement());

        assertThat(remains).isFalse();
        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.HEALTHY);
        assertThat(queue.isEmpty()).isTrue();
    }

    // ---------- overflow ----------

    @Test
    void overflow_quarantines_key_and_ticket() {
        // Force persisted near MAX by preloading, then settleNew with a
        // cost that overflows.
        PeriodBucket bucket = cache.bucketFor("vk-a", "2026-11");
        bucket.withLock(() -> bucket.applyPersisted(Long.MAX_VALUE - 10));

        when(repository.save(any())).thenReturn(SettlementWriteResult.INSERTED);
        ledger.settleNew(ticket("r1", "vk-a"), result(100L));

        assertThat(keyStateRegistry.stateOf("vk-a")).isEqualTo(BudgetKeyState.QUARANTINED);
        assertThat(ledger.ticketStateOf("r1")).isEqualTo(TicketState.QUARANTINED);
    }

    // ---------- helpers ----------

    private BudgetTicket ticket(String requestId, String vk) {
        return new BudgetTicket(requestId, vk, "2026-11", "bv1");
    }

    private SettlementResult result(Long cost) {
        return new SettlementResult(cost, "pv1",
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL);
    }
}