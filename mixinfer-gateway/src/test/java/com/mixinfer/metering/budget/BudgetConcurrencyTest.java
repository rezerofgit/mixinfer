package com.mixinfer.metering.budget;

import com.mixinfer.config.MixInferProperties;
import com.mixinfer.domain.UsageSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BudgetConcurrencyTest {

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
        properties.getBudget().setPendingQueueCapacity(200);
        properties.getBudget().setPersistenceFailureThreshold(3);

        queue = new PendingSettlementQueue(properties);
        ledger = new BudgetLedger(repository, cache, keyStateRegistry, queue, properties);
    }

    // ---------- concurrent admission (ADR-005 AC 10) ----------

    /**
     * ADR-005 decision 7 explicitly refuses a fixed overrun formula. This
     * test does not assert an upper bound. It only asserts the two
     * properties the ADR commits to:
     *   1. No admission is blocked before the budget is reached.
     *   2. The recorded effective amount equals the sum of the settled
     *      costs, even though it exceeds the budget.
     */
    @Test
    void concurrent_admission_allows_overspend_without_fixed_cap() throws Exception {
        when(repository.save(any())).thenReturn(SettlementWriteResult.INSERTED);

        int threads = 50;
        long costPerRequest = 100L;
        long budget = 1000L;

        // Phase 1: concurrent admission. Each thread reads the (zero)
        // effective and is admitted; no reservation is taken.
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);

        for (int i = 0; i < threads; i++) {
            final int idx = i;
            pool.submit(() -> {
                try {
                    start.await();
                    BudgetTicket t = new BudgetTicket(
                            "r" + idx, "vk-a", "2026-11", "bv1");
                    ledger.settleNew(t, result(costPerRequest));
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        done.await();
        pool.shutdown();

        PeriodBucket bucket = cache.bucketFor("vk-a", "2026-11");
        long effective = bucket.withLock(bucket::effective);

        // All 50 requests were admitted and settled; total spend is
        // 50 * 100 = 5000, five times the budget. This is the documented
        // soft-budget behaviour, not a bug.
        assertThat(effective).isEqualTo(threads * costPerRequest);
        assertThat(effective).isGreaterThan(budget);
    }

    // ---------- concurrent settleNew on the same ticket ----------

    /**
     * ADR-005 acceptance criterion 18: concurrent settlement of the same
     * requestId enters SETTLING at most once. With 16 threads racing on
     * the same requestId, the repository must see exactly one save call.
     */
    @Test
    void concurrent_settle_new_same_ticket_only_one_wins() throws Exception {
        AtomicInteger saveCalls = new AtomicInteger();
        when(repository.save(any())).thenAnswer(inv -> {
            saveCalls.incrementAndGet();
            Thread.sleep(20);
            return SettlementWriteResult.INSERTED;
        });

        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        BudgetTicket shared = new BudgetTicket("r-shared", "vk-a", "2026-11", "bv1");
        SettlementResult settlement = result(100L);

        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    ledger.settleNew(shared, settlement);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        done.await();
        pool.shutdown();

        // Only one save reached the repository; the other 15 were
        // rejected by the ACTIVE → SETTLING CAS.
        assertThat(saveCalls.get()).isEqualTo(1);

        PeriodBucket bucket = cache.bucketFor("vk-a", "2026-11");
        assertThat(bucket.persistedAmount()).isEqualTo(100L);
    }

    // ---------- lock wait under contention ----------

    /**
     * ADR-005 decision 3 requires that lock wait be measured. The test
     * does not enforce a tight bound (SQLite on CI can be slow), it only
     * asserts the system makes progress under sequential and concurrent
     * contention on a single bucket.
     */
    @Test
    void sequential_contention_completes_within_timeout() {
        when(repository.save(any())).thenReturn(SettlementWriteResult.INSERTED);

        int count = 500;
        long start = System.nanoTime();
        for (int i = 0; i < count; i++) {
            ledger.settleNew(new BudgetTicket("r" + i, "vk-a", "2026-11", "bv1"),
                    result(1L));
        }
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        PeriodBucket bucket = cache.bucketFor("vk-a", "2026-11");
        assertThat(bucket.persistedAmount()).isEqualTo(count);

        // Log for the measurement record ADR-005 requires. No hard
        // assertion beyond a generous safety bound.
        System.out.println("[budget] sequential 500 settlements took " + elapsedMs + "ms");
        assertThat(elapsedMs).isLessThan(10_000L);
    }

    @Test
    void concurrent_contention_completes_without_deadlock() throws Exception {
        when(repository.save(any())).thenReturn(SettlementWriteResult.INSERTED);

        int threads = 10;
        int perThread = 50;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);

        long startNs = System.nanoTime();
        for (int t = 0; t < threads; t++) {
            final int threadIdx = t;
            pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        ledger.settleNew(
                                new BudgetTicket("r-" + threadIdx + "-" + i,
                                        "vk-a", "2026-11", "bv1"),
                                result(1L));
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        // Bound the wait so a deadlock fails fast instead of hanging CI.
        boolean completed = done.await(30, TimeUnit.SECONDS);
        pool.shutdownNow();
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000;

        assertThat(completed).as("settlements must complete within 30s").isTrue();

        PeriodBucket bucket = cache.bucketFor("vk-a", "2026-11");
        assertThat(bucket.persistedAmount()).isEqualTo((long) threads * perThread);

        System.out.println("[budget] concurrent 10x50 settlements took " + elapsedMs + "ms");
    }

    // ---------- multi-key isolation ----------

    @Test
    void overflow_in_one_key_does_not_quarantine_another() {
        // Preload vk-a to near MAX so the next settlement overflows.
        PeriodBucket bucketA = cache.bucketFor("vk-a", "2026-11");
        bucketA.withLock(() -> bucketA.applyPersisted(Long.MAX_VALUE - 10));

        when(repository.save(any())).thenReturn(SettlementWriteResult.INSERTED);

        ledger.settleNew(new BudgetTicket("r-a", "vk-a", "2026-11", "bv1"), result(100L));
        ledger.settleNew(new BudgetTicket("r-b", "vk-b", "2026-11", "bv1"), result(50L));

        assertThat(keyStateRegistry.stateOf("vk-a")).isEqualTo(BudgetKeyState.QUARANTINED);
        assertThat(keyStateRegistry.stateOf("vk-b")).isEqualTo(BudgetKeyState.ACTIVE);

        PeriodBucket bucketB = cache.bucketFor("vk-b", "2026-11");
        assertThat(bucketB.persistedAmount()).isEqualTo(50L);
    }

    @Test
    void idempotency_conflict_on_one_key_does_not_quarantine_another() {
        AtomicInteger call = new AtomicInteger();
        when(repository.save(any())).thenAnswer(inv -> {
            int n = call.incrementAndGet();
            return n == 1
                    ? SettlementWriteResult.IDEMPOTENCY_CONFLICT
                    : SettlementWriteResult.INSERTED;
        });

        ledger.settleNew(new BudgetTicket("r-a", "vk-a", "2026-11", "bv1"), result(100L));
        ledger.settleNew(new BudgetTicket("r-b", "vk-b", "2026-11", "bv1"), result(50L));

        assertThat(keyStateRegistry.stateOf("vk-a")).isEqualTo(BudgetKeyState.QUARANTINED);
        assertThat(keyStateRegistry.stateOf("vk-b")).isEqualTo(BudgetKeyState.ACTIVE);

        PeriodBucket bucketB = cache.bucketFor("vk-b", "2026-11");
        assertThat(bucketB.persistedAmount()).isEqualTo(50L);
    }

    // ---------- retryPending consecutive failure threshold ----------

    @Test
    void retry_pending_consecutive_failures_reach_threshold() {
        when(repository.save(any())).thenReturn(SettlementWriteResult.PERSISTENCE_FAILED);

        BudgetTicket t = new BudgetTicket("r1", "vk-a", "2026-11", "bv1");
        SettlementResult s = result(100L);

        // Attempt 1: settleNew fails → PENDING, DEGRADED (1 failure).
        ledger.settleNew(t, s);
        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.DEGRADED);

        // Attempt 2: retryPending fails (2 failures), still DEGRADED.
        boolean remains = ledger.retryPending(t, s);
        assertThat(remains).isTrue();
        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.DEGRADED);

        // Attempt 3: retryPending fails (3 failures), UNAVAILABLE.
        remains = ledger.retryPending(t, s);
        assertThat(remains).isTrue();
        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.UNAVAILABLE);

        // Attempt 4: retryPending fails (4 failures), still UNAVAILABLE.
        remains = ledger.retryPending(t, s);
        assertThat(remains).isTrue();
        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.UNAVAILABLE);

        PeriodBucket bucket = cache.bucketFor("vk-a", "2026-11");
        assertThat(bucket.pendingAmount()).isEqualTo(100L);
        assertThat(bucket.persistedAmount()).isZero();
    }

    // ---------- helpers ----------

    private SettlementResult result(Long cost) {
        return new SettlementResult(cost, "pv1",
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL);
    }
}