package com.mixinfer.metering.budget;

import com.mixinfer.auth.VirtualKey;
import com.mixinfer.auth.VirtualKeyRegistry;
import com.mixinfer.config.MixInferProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P1-1: a request that arrives before {@code loadFromDatabase()} has
 * completed must be rejected (503), never admitted against an empty
 * cache (ADR-005 decision 4 recovery rule 2).
 */
class BudgetLedgerStartupFailClosedTest {

    VirtualKeyRegistry registry;
    BudgetCache cache;
    BudgetKeyStateRegistry keyStateRegistry;
    BudgetRepository repository;
    PendingSettlementQueue queue;
    MixInferProperties properties;

    @BeforeEach
    void setUp() {
        registry = mock(VirtualKeyRegistry.class);
        cache = new BudgetCache();
        keyStateRegistry = new BudgetKeyStateRegistry();
        repository = mock(BudgetRepository.class);
        properties = new MixInferProperties();
        properties.getBudget().setPendingQueueCapacity(10);
        queue = new PendingSettlementQueue(properties);

        when(registry.findById("vk-a")).thenReturn(Optional.of(
                VirtualKey.builder()
                        .id("vk-a").name("a").key("sk-a")
                        .budget(new Budget(1000L, "bv1"))
                        .build()));
    }

    @Test
    void new_ledger_starts_unavailable_with_startup_reason() {
        BudgetLedger ledger = new BudgetLedger(
                repository, cache, keyStateRegistry, queue, properties);

        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.UNAVAILABLE);
        assertThat(ledger.getUnavailableReason()).isEqualTo("STARTUP_NOT_LOADED");
    }

    @Test
    void admission_before_load_is_rejected() {
        BudgetLedger ledger = new BudgetLedger(
                repository, cache, keyStateRegistry, queue, properties);
        BudgetEnforcer enforcer = enforcerFor(ledger);

        BudgetDecision d = enforcer.check("vk-a", "r-early");

        assertThat(d).isInstanceOf(BudgetDecision.Unavailable.class);
        assertThat(((BudgetDecision.Unavailable) d).reason())
                .contains("unavailable");
    }

    @Test
    void admission_after_successful_load_is_allowed() {
        when(repository.sumForPeriod("vk-a", BudgetPeriod.current())).thenReturn(0L);

        BudgetLedger ledger = new BudgetLedger(
                repository, cache, keyStateRegistry, queue, properties);
        ledger.loadFromDatabase();
        BudgetEnforcer enforcer = enforcerFor(ledger);

        BudgetDecision d = enforcer.check("vk-a", "r-after");

        assertThat(d).isInstanceOf(BudgetDecision.Allowed.class);
        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.HEALTHY);
    }

    @Test
    void load_failure_keeps_ledger_unavailable() {
        when(repository.sumForPeriod("vk-a", BudgetPeriod.current()))
                .thenThrow(new RuntimeException("DB down"));

        MixInferProperties withKeys = withVirtualKey("vk-a");
        BudgetLedger ledger = new BudgetLedger(
                repository, cache, keyStateRegistry,
                new PendingSettlementQueue(withKeys), withKeys);

        ledger.loadFromDatabase();

        assertThat(ledger.getState()).isEqualTo(BudgetLedgerState.UNAVAILABLE);
        assertThat(ledger.getUnavailableReason()).isEqualTo("STARTUP_NOT_LOADED");
    }

    private BudgetEnforcer enforcerFor(BudgetLedger ledger) {
        Clock clock = Clock.fixed(Instant.parse("2026-11-15T10:00:00Z"), ZoneOffset.UTC);
        return new BudgetEnforcer(
                registry, cache, keyStateRegistry, ledger,
                properties.getBudget(), clock);
    }

    private MixInferProperties withVirtualKey(String id) {
        MixInferProperties p = new MixInferProperties();
        p.getBudget().setPendingQueueCapacity(10);
        MixInferProperties.VirtualKeyConfig cfg = new MixInferProperties.VirtualKeyConfig();
        cfg.setId(id);
        cfg.setName(id);
        cfg.setKey("sk-" + id);
        MixInferProperties.BudgetConfig b = new MixInferProperties.BudgetConfig();
        b.setMicrocentsPerMonth(1000L);
        cfg.setBudget(b);
        p.setVirtualKeys(java.util.List.of(cfg));
        return p;
    }
}