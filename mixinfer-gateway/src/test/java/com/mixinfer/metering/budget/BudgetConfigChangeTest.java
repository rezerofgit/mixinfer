package com.mixinfer.metering.budget;

import com.mixinfer.auth.VirtualKey;
import com.mixinfer.auth.VirtualKeyRegistry;
import com.mixinfer.config.MixInferProperties;
import com.mixinfer.domain.UsageSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies ADR-005 decision 11 config-change semantics:
 *
 * <ul>
 *   <li>Restarting with a lower budget leaves the consumed amount intact.</li>
 *   <li>If the new budget is {@code <=} consumed, every request is
 *       immediately rejected (admission rule is {@code effective >= budget}).</li>
 *   <li>If the new budget is {@code >} consumed, requests proceed again.</li>
 * </ul>
 *
 * <p>Simulated by loading a fresh {@link BudgetLedger} from a mocked
 * repository (startup recovery) and constructing a fresh
 * {@link BudgetEnforcer} with the new budget. The scenario models an
 * operator editing {@code application.yml} and restarting.
 */
class BudgetConfigChangeTest {

    VirtualKeyRegistry registry;
    BudgetCache cache;
    BudgetKeyStateRegistry keyStateRegistry;
    BudgetRepository repository;
    PendingSettlementQueue queue;
    MixInferProperties properties;
    BudgetLedger ledger;
    BudgetEnforcer enforcer;

    private static final String PERIOD = BudgetPeriod.current();

    @BeforeEach
    void setUp() {
        registry = mock(VirtualKeyRegistry.class);
        cache = new BudgetCache();
        keyStateRegistry = new BudgetKeyStateRegistry();
        repository = mock(BudgetRepository.class);
        properties = new MixInferProperties();
        properties.getBudget().setPendingQueueCapacity(10);
        properties.getBudget().setPersistenceFailureThreshold(3);
        queue = new PendingSettlementQueue(properties);
    }

    // ---------- restart + lower budget ----------

    @Test
    void restart_with_lower_budget_immediately_rejects() {
        startWithConsumed(400L);
        changeBudgetTo(300L);
        buildLedgerAndEnforcer();

        BudgetDecision d = enforcer.check("vk-a", "r-new");

        assertThat(d).isInstanceOf(BudgetDecision.Exceeded.class);
        assertThat(((BudgetDecision.Exceeded) d).spentMicrocents()).isEqualTo(400L);
        assertThat(((BudgetDecision.Exceeded) d).budgetMicrocents()).isEqualTo(300L);
    }

    @Test
    void restart_with_equal_budget_immediately_rejects() {
        startWithConsumed(400L);
        changeBudgetTo(400L);
        buildLedgerAndEnforcer();

        BudgetDecision d = enforcer.check("vk-a", "r-new");

        assertThat(d).isInstanceOf(BudgetDecision.Exceeded.class);
    }

    @Test
    void restart_with_higher_budget_allows() {
        startWithConsumed(400L);
        changeBudgetTo(1000L);
        buildLedgerAndEnforcer();

        BudgetDecision d = enforcer.check("vk-a", "r-new");

        assertThat(d).isInstanceOf(BudgetDecision.Allowed.class);
        assertThat(((BudgetDecision.Allowed) d).ticket()).isNotNull();
    }

    @Test
    void consumed_amount_is_not_reset_by_config_change() {
        startWithConsumed(400L);
        changeBudgetTo(500L);
        buildLedgerAndEnforcer();

        assertThat(cache.bucketFor("vk-a", PERIOD).persistedAmount())
                .isEqualTo(400L);
    }

    // ---------- helpers ----------

    private void startWithConsumed(long amount) {
        when(repository.sumForPeriod("vk-a", PERIOD)).thenReturn(amount);
    }

    private void changeBudgetTo(long newBudgetMicrocents) {
        MixInferProperties.VirtualKeyConfig cfg =
                new MixInferProperties.VirtualKeyConfig();
        cfg.setId("vk-a");
        cfg.setName("a");
        cfg.setKey("sk-a");
        MixInferProperties.BudgetConfig b = new MixInferProperties.BudgetConfig();
        b.setMicrocentsPerMonth(newBudgetMicrocents);
        cfg.setBudget(b);
        properties.setVirtualKeys(List.of(cfg));

        when(registry.findById("vk-a")).thenReturn(Optional.of(
                VirtualKey.builder()
                        .id("vk-a").name("a").key("sk-a")
                        .budget(new Budget(newBudgetMicrocents,
                                "v-" + newBudgetMicrocents))
                        .build()));
    }

    private void buildLedgerAndEnforcer() {
        ledger = new BudgetLedger(repository, cache, keyStateRegistry, queue, properties);
        ledger.loadFromDatabase();
        // The clock must fall inside PERIOD (= BudgetPeriod.current());
        // otherwise the enforcer reads a different month's bucket than the
        // one loadFromDatabase() wrote to.
        Clock clock = Clock.fixed(
                YearMonth.parse(PERIOD).atDay(15).atTime(10, 0)
                        .toInstant(ZoneOffset.UTC),
                ZoneOffset.UTC);
        enforcer = new BudgetEnforcer(
                registry, cache, keyStateRegistry, ledger,
                properties.getBudget(), clock);
    }

    @SuppressWarnings("unused")
    private SettlementResult result(Long cost) {
        return new SettlementResult(cost, "pv1",
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL);
    }
}