package com.mixinfer.metering.budget;

import com.mixinfer.auth.VirtualKey;
import com.mixinfer.auth.VirtualKeyRegistry;
import com.mixinfer.config.MixInferProperties;
import com.mixinfer.domain.UsageSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P1-4: admission read, comparison, ticket creation and active-counter
 * increment run in one bucket critical section (ADR-005 decision 3),
 * and overflow during admission is caught and quarantined
 * (ADR-005 decision 4).
 */
class BudgetEnforcerLockTest {

    VirtualKeyRegistry registry;
    BudgetCache cache;
    BudgetKeyStateRegistry keyStateRegistry;
    BudgetRepository repository;
    PendingSettlementQueue queue;
    MixInferProperties properties;
    BudgetLedger ledger;
    BudgetEnforcer enforcer;

    private static final String PERIOD = "2026-11";

    @BeforeEach
    void setUp() {
        registry = mock(VirtualKeyRegistry.class);
        cache = new BudgetCache();
        keyStateRegistry = new BudgetKeyStateRegistry();
        repository = mock(BudgetRepository.class);
        properties = new MixInferProperties();
        properties.getBudget().setPendingQueueCapacity(10);
        queue = new PendingSettlementQueue(properties);
        ledger = new BudgetLedger(repository, cache, keyStateRegistry, queue, properties);
        ledger.loadFromDatabase();

        Clock clock = Clock.fixed(Instant.parse("2026-11-15T10:00:00Z"), ZoneOffset.UTC);
        enforcer = new BudgetEnforcer(
                registry, cache, keyStateRegistry, ledger,
                properties.getBudget(), clock);
    }

    // ---------- overflow during admission ----------

    @Test
    void overflow_during_admission_quarantines_key() {
        stubKey("vk-a", 1000L);
        PeriodBucket bucket = cache.bucketFor("vk-a", PERIOD);
        bucket.withLock(() -> {
            bucket.applyPersisted(Long.MAX_VALUE);
            bucket.applyPending(1L);
        });

        BudgetDecision d = enforcer.check("vk-a", "r1");

        assertThat(d).isInstanceOf(BudgetDecision.Unavailable.class);
        assertThat(((BudgetDecision.Unavailable) d).reason()).contains("overflow");
        assertThat(keyStateRegistry.stateOf("vk-a")).isEqualTo(BudgetKeyState.QUARANTINED);
    }

    // ---------- one-lock atomicity ----------

    /**
     * When a settlement holds the bucket lock, an admission attempt on
     * the same bucket must wait. After the settlement completes, the
     * admission reads the post-settlement effective and rejects on the
     * updated amount.
     *
     * <p>If read and increment were split into two lock acquisitions,
     * the admission could read pre-settlement effective, then a
     * settlement could complete, then the admission would still be
     * admitted based on the stale reading. The combined lock closes
     * that window.
     */
    @Test
    void admission_waits_and_uses_post_settlement_effective() throws Exception {
        stubKey("vk-a", 120L);   // budget 120

        // Preload with 100 so pre-settlement effective is below budget.
        PeriodBucket bucket = cache.bucketFor("vk-a", PERIOD);
        bucket.withLock(() -> bucket.applyPersisted(100L));

        CountDownLatch saveStarted = new CountDownLatch(1);
        CountDownLatch saveProceed = new CountDownLatch(1);
        when(repository.save(any())).thenAnswer(inv -> {
            saveStarted.countDown();
            saveProceed.await(5, TimeUnit.SECONDS);
            return SettlementWriteResult.INSERTED;
        });

        // Background settlement adds 50 → effective becomes 150 > 120.
        Thread settleThread = new Thread(() ->
                ledger.settleNew(
                        new BudgetTicket("r-settle", "vk-a", PERIOD, "bv1"),
                        result(50L)));
        settleThread.start();
        assertThat(saveStarted.await(5, TimeUnit.SECONDS)).isTrue();

        // Admission attempt on the same bucket must block until the
        // settlement releases the lock.
        AtomicReference<BudgetDecision> decision = new AtomicReference<>();
        CountDownLatch checkDone = new CountDownLatch(1);
        Thread checkThread = new Thread(() -> {
            decision.set(enforcer.check("vk-a", "r-check"));
            checkDone.countDown();
        });
        checkThread.start();

        assertThat(checkDone.await(200, TimeUnit.MILLISECONDS))
                .as("admission must wait while settlement holds the bucket lock")
                .isFalse();

        saveProceed.countDown();
        settleThread.join(5000);
        assertThat(checkDone.await(5000, TimeUnit.MILLISECONDS)).isTrue();
        checkThread.join(1000);

        // Had the admission read pre-settlement (100), it would have
        // returned Allowed. It must see 150 and reject.
        assertThat(decision.get()).isInstanceOf(BudgetDecision.Exceeded.class);
        BudgetDecision.Exceeded ex = (BudgetDecision.Exceeded) decision.get();
        assertThat(ex.spentMicrocents()).isEqualTo(150L);
        assertThat(ex.budgetMicrocents()).isEqualTo(120L);
    }

    private void stubKey(String id, long budget) {
        when(registry.findById(id)).thenReturn(Optional.of(
                VirtualKey.builder()
                        .id(id).name(id).key("sk-" + id)
                        .budget(new Budget(budget, "bv-" + budget))
                        .build()));
    }

    private SettlementResult result(Long cost) {
        return new SettlementResult(cost, "pv1",
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL);
    }
}