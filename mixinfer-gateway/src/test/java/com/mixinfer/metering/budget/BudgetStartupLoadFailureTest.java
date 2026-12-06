package com.mixinfer.metering.budget;

import com.mixinfer.auth.VirtualKey;
import com.mixinfer.auth.VirtualKeyRegistry;
import com.mixinfer.config.MixInferProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies ADR-005 decision 4 recovery rule 2 and rule 6: when the
 * startup load fails, the ledger becomes UNAVAILABLE, budget-configured
 * keys are rejected with 503 until a successful restart, and keys
 * without a budget are unaffected.
 */
class BudgetStartupLoadFailureTest {

    VirtualKeyRegistry registry;
    BudgetCache cache;
    BudgetKeyStateRegistry keyStateRegistry;
    BudgetRepository repository;
    PendingSettlementQueue queue;
    MixInferProperties properties;
    BudgetLedger ledger;
    BudgetEnforcer enforcer;

    @BeforeEach
    void setUp() {
        registry = mock(VirtualKeyRegistry.class);
        cache = new BudgetCache();
        keyStateRegistry = new BudgetKeyStateRegistry();
        repository = mock(BudgetRepository.class);
        properties = new MixInferProperties();
        properties.getBudget().setPendingQueueCapacity(10);
        queue = new PendingSettlementQueue(properties);
    }

    @Test
    void db_failure_during_load_transitions_to_unavailable() {
        configureKeys("vk-a");
        when(repository.sumForPeriod("vk-a", BudgetPeriod.current()))
                .thenThrow(new RuntimeException("DB down"));

        ledger = new BudgetLedger(repository, cache, keyStateRegistry, queue, properties);
        ledger.loadFromDatabase();

        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.UNAVAILABLE);
    }

    @Test
    void unavailable_ledger_rejects_budget_key_with_unavailable_decision() {
        configureKeys("vk-a");
        when(repository.sumForPeriod("vk-a", BudgetPeriod.current()))
                .thenThrow(new RuntimeException("DB down"));

        ledger = new BudgetLedger(repository, cache, keyStateRegistry, queue, properties);
        ledger.loadFromDatabase();

        stubRegistry("vk-a", new Budget(1000L, "bv1"));
        enforcer = buildEnforcer();

        BudgetDecision d = enforcer.check("vk-a", "r1");

        assertThat(d).isInstanceOf(BudgetDecision.Unavailable.class);
    }

    @Test
    void unavailable_ledger_does_not_affect_key_without_budget() {
        configureKeys("vk-a");
        when(repository.sumForPeriod("vk-a", BudgetPeriod.current()))
                .thenThrow(new RuntimeException("DB down"));

        ledger = new BudgetLedger(repository, cache, keyStateRegistry, queue, properties);
        ledger.loadFromDatabase();
        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.UNAVAILABLE);

        // vk-free has no budget configured.
        when(registry.findById("vk-free")).thenReturn(Optional.of(
                VirtualKey.builder()
                        .id("vk-free").name("free").key("sk-free")
                        .build()));
        enforcer = buildEnforcer();

        BudgetDecision d = enforcer.check("vk-free", "r1");

        assertThat(d).isInstanceOf(BudgetDecision.Allowed.class);
        assertThat(((BudgetDecision.Allowed) d).ticket()).isNull();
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

    private void stubRegistry(String id, Budget budget) {
        when(registry.findById(id)).thenReturn(Optional.of(
                VirtualKey.builder()
                        .id(id).name(id).key("sk-" + id).budget(budget)
                        .build()));
    }

    private BudgetEnforcer buildEnforcer() {
        Clock clock = Clock.fixed(Instant.parse("2026-11-15T10:00:00Z"),
                ZoneOffset.UTC);
        return new BudgetEnforcer(
                registry, cache, keyStateRegistry, ledger,
                properties.getBudget(), clock);
    }
}