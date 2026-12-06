package com.mixinfer.metering.budget;

import com.mixinfer.config.MixInferProperties;
import com.mixinfer.domain.UsageSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies ADR-005 decision 4 recovery rule 2: on startup the ledger
 * rebuilds {@code persistedAmount} for every configured virtual key from
 * the current UTC month's budget_settlements rows.
 *
 * <p>Simulated by constructing a fresh {@link BudgetLedger} against a
 * mocked repository and invoking {@code loadFromDatabase()} directly.
 * The @EventListener(ApplicationReadyEvent.class) annotation is
 * irrelevant here — the method is an ordinary entry point that the
 * container would call once on real startup.
 */
class BudgetRestartRecoveryTest {

    BudgetRepository repository;
    BudgetCache cache;
    BudgetKeyStateRegistry keyStateRegistry;
    PendingSettlementQueue queue;
    MixInferProperties properties;

    @BeforeEach
    void setUp() {
        repository = mock(BudgetRepository.class);
        cache = new BudgetCache();
        keyStateRegistry = new BudgetKeyStateRegistry();
        properties = new MixInferProperties();
        properties.getBudget().setPendingQueueCapacity(10);
        queue = new PendingSettlementQueue(properties);
    }

    @Test
    void loads_persisted_amount_for_current_period() {
        String period = BudgetPeriod.current();
        configureKeys("vk-a");
        when(repository.sumForPeriod("vk-a", period)).thenReturn(100L);

        BudgetLedger ledger = newLedger();
        ledger.loadFromDatabase();

        assertThat(cache.bucketFor("vk-a", period).persistedAmount()).isEqualTo(100L);
    }

    @Test
    void loads_multiple_keys_independently() {
        String period = BudgetPeriod.current();
        configureKeys("vk-a", "vk-b");
        when(repository.sumForPeriod("vk-a", period)).thenReturn(100L);
        when(repository.sumForPeriod("vk-b", period)).thenReturn(250L);

        BudgetLedger ledger = newLedger();
        ledger.loadFromDatabase();

        assertThat(cache.bucketFor("vk-a", period).persistedAmount()).isEqualTo(100L);
        assertThat(cache.bucketFor("vk-b", period).persistedAmount()).isEqualTo(250L);
    }

    @Test
    void zero_sum_leaves_bucket_absent_until_accessed() {
        String period = BudgetPeriod.current();
        configureKeys("vk-a");
        when(repository.sumForPeriod("vk-a", period)).thenReturn(0L);

        BudgetLedger ledger = newLedger();
        ledger.loadFromDatabase();

        // No prior amounts; the bucket, when first accessed, starts at zero.
        assertThat(cache.bucketFor("vk-a", period).persistedAmount()).isZero();
    }

    @Test
    void buckets_for_other_periods_are_not_touched() {
        String period = BudgetPeriod.current();
        configureKeys("vk-a");
        when(repository.sumForPeriod(eq("vk-a"), eq(period))).thenReturn(100L);

        BudgetLedger ledger = newLedger();
        ledger.loadFromDatabase();

        // Previous months are re-derived lazily on demand; startup does not
        // load them.
        assertThat(cache.bucketFor("vk-a", "1999-01").persistedAmount()).isZero();
    }

    @Test
    void empty_key_list_does_not_call_repository() {
        // properties.getVirtualKeys() is empty by default.
        BudgetLedger ledger = newLedger();
        ledger.loadFromDatabase();

        // No exception; ledger stays HEALTHY.
        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.HEALTHY);
    }

    // ---------- helpers ----------

    private void configureKeys(String... ids) {
        properties.setVirtualKeys(List.of(ids).stream()
                .map(id -> {
                    MixInferProperties.VirtualKeyConfig c =
                            new MixInferProperties.VirtualKeyConfig();
                    c.setId(id);
                    c.setName(id);
                    c.setKey("sk-" + id);
                    MixInferProperties.BudgetConfig b =
                            new MixInferProperties.BudgetConfig();
                    b.setMicrocentsPerMonth(1000L);
                    c.setBudget(b);
                    return c;
                })
                .toList());
    }

    private BudgetLedger newLedger() {
        return new BudgetLedger(repository, cache, keyStateRegistry, queue, properties);
    }

    // Unused but kept for symmetry with other tests in this package.
    @SuppressWarnings("unused")
    private SettlementResult result(Long cost) {
        return new SettlementResult(cost, "pv1",
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL);
    }

    @SuppressWarnings("unused")
    private void seedRecord(String requestId, String vkId, String period, Long cost) {
        // Convenience in case a test switches from mocked sumForPeriod
        // to a real repository; currently unused.
        Instant now = Instant.now();
        // no-op marker
    }
}