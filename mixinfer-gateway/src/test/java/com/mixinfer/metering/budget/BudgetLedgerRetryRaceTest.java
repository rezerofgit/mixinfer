package com.mixinfer.metering.budget;

import com.mixinfer.config.MixInferProperties;
import com.mixinfer.domain.UsageSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Concurrent regression test for the retry-in-flight race found during
 * V0.4.1 release review.
 *
 * <p>Scenario: A is in {@code retryPending}, blocked inside
 * {@code repository.save}. B succeeds on another key and calls
 * {@code onPersistenceHealthy}. Before the RETRYING fix, A's state was
 * {@code SETTLING}, which {@code hasPendingTickets} did not count, so B
 * recovered the ledger to {@code HEALTHY} while A's retry was still in
 * flight. Under {@code degraded-mode: strict} that would have admitted
 * a request that should have been rejected.
 *
 * <p>This test is different from the earlier sequential regression
 * tests: the latch forces A to be inside the DB call while B decides.
 * On the pre-fix code the assertion at step 5 fails; on the post-fix
 * code it passes.
 */
class BudgetLedgerRetryRaceTest {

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

    @Test
    void concurrent_success_does_not_recover_healthy_while_retry_is_in_flight() throws Exception {
        CountDownLatch aInRetrySave = new CountDownLatch(1);
        CountDownLatch aMayFinish = new CountDownLatch(1);
        AtomicBoolean aFirstCall = new AtomicBoolean(true);

        when(repository.save(any())).thenAnswer(inv -> {
            BudgetSettlementRecord r = inv.getArgument(0);
            if (r.requestId().equals("r-a")) {
                if (aFirstCall.getAndSet(false)) {
                    // First attempt of A: fails immediately, produces PENDING.
                    return SettlementWriteResult.PERSISTENCE_FAILED;
                }
                // Retry of A: signal that we are inside the DB call,
                // wait for B to complete, then fail again.
                aInRetrySave.countDown();
                assertThat(aMayFinish.await(5, TimeUnit.SECONDS)).isTrue();
                return SettlementWriteResult.PERSISTENCE_FAILED;
            }
            // B: success.
            return SettlementWriteResult.INSERTED;
        });

        // Step 1: A first attempt fails -> PENDING + DEGRADED.
        ledger.settleNew(ticket("r-a"), result(100L));
        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.DEGRADED);
        assertThat(ledger.ticketStateOf("r-a")).isEqualTo(TicketState.PENDING);

        // Step 2: start A's retry on a separate thread; it parks inside
        // repository.save (the mock answer above).
        PendingSettlementQueue.PendingSettlement pending = queue.poll();
        assertThat(pending).isNotNull();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        Future<?> retryFuture = pool.submit(
                () -> ledger.retryPending(pending.ticket(), pending.settlement()));

        // Step 3: wait until A is inside the DB call.
        assertThat(aInRetrySave.await(5, TimeUnit.SECONDS)).isTrue();

        // Step 4: B succeeds on another key while A is still retrying.
        ledger.settleNew(ticket("r-b"), result(50L));

        // Step 5: the ledger must not have recovered HEALTHY. Before the
        // RETRYING fix, A was SETTLING, hasPendingTickets returned false,
        // and this assertion failed.
        assertThat(ledger.getState())
                .as("must not recover HEALTHY while a retry is in flight")
                .isEqualTo(BudgetLedgerState.DEGRADED);

        // Step 6: release A; the retry fails and returns to PENDING.
        aMayFinish.countDown();
        try {
            retryFuture.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdown();
        }

        // Final state: A is PENDING again, ledger still DEGRADED.
        assertThat(ledger.ticketStateOf("r-a")).isEqualTo(TicketState.PENDING);
        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.DEGRADED);
    }

    @Test
    void retry_completion_then_recovers_healthy() throws Exception {
        CountDownLatch aInRetrySave = new CountDownLatch(1);
        CountDownLatch aMayFinish = new CountDownLatch(1);
        AtomicBoolean aFirstCall = new AtomicBoolean(true);

        when(repository.save(any())).thenAnswer(inv -> {
            BudgetSettlementRecord r = inv.getArgument(0);
            if (r.requestId().equals("r-a")) {
                if (aFirstCall.getAndSet(false)) {
                    return SettlementWriteResult.PERSISTENCE_FAILED;
                }
                aInRetrySave.countDown();
                assertThat(aMayFinish.await(5, TimeUnit.SECONDS)).isTrue();
                return SettlementWriteResult.INSERTED;   // retry succeeds
            }
            return SettlementWriteResult.INSERTED;
        });

        ledger.settleNew(ticket("r-a"), result(100L));
        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.DEGRADED);

        PendingSettlementQueue.PendingSettlement pending = queue.poll();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        Future<?> retryFuture = pool.submit(
                () -> ledger.retryPending(pending.ticket(), pending.settlement()));
        assertThat(aInRetrySave.await(5, TimeUnit.SECONDS)).isTrue();

        // While retry is in flight, state stays DEGRADED (RETRYING counts).
        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.DEGRADED);

        aMayFinish.countDown();
        try {
            retryFuture.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdown();
        }

        // After retry completion, self-recovery is allowed.
        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.HEALTHY);
        assertThat(ledger.ticketStateOf("r-a")).isNull();
        assertThat(queue.isEmpty()).isTrue();
    }

    private BudgetTicket ticket(String requestId) {
        return new BudgetTicket(requestId, "vk-" + requestId, "2026-11", "bv1");
    }

    private SettlementResult result(Long cost) {
        return new SettlementResult(cost, "pv1",
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL);
    }
}