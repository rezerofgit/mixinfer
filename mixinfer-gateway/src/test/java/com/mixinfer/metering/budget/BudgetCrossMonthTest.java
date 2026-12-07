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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies ADR-005 decision 6: a request's budget period is fixed at
 * admission time and carried on the {@link BudgetTicket}; settlement must
 * never recompute it from the current clock.
 */
class BudgetCrossMonthTest {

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

    // ---------- Enforcer derives period from its clock ----------

    @Test
    void enforcer_at_month_end_issues_period_of_that_month() {
        BudgetEnforcer enforcer = enforcerAt("2026-11-30T23:59:00Z");

        BudgetTicket ticket = ((BudgetDecision.Allowed)
                enforcer.check("vk-a", "r1")).ticket();

        assertThat(ticket).isNotNull();
        assertThat(ticket.period()).isEqualTo("2026-11");
    }

    @Test
    void enforcer_at_next_month_start_issues_next_month_period() {
        BudgetEnforcer enforcer = enforcerAt("2026-12-01T00:00:00Z");

        BudgetTicket ticket = ((BudgetDecision.Allowed)
                enforcer.check("vk-a", "r2")).ticket();

        assertThat(ticket.period()).isEqualTo("2026-12");
    }

    @Test
    void enforcer_at_year_end_issues_december_period() {
        BudgetEnforcer enforcer = enforcerAt("2026-12-31T23:59:59Z");

        BudgetTicket ticket = ((BudgetDecision.Allowed)
                enforcer.check("vk-a", "r3")).ticket();

        assertThat(ticket.period()).isEqualTo("2026-12");
    }

    // ---------- Ledger uses the ticket period, never the current clock ----------

    @Test
    void settlement_records_ticket_period_even_when_clock_has_moved_on() {
        // The test process clock is real wall-clock time; the ticket was
        // admitted in November. If settlement used Instant.now(), the
        // record's period would be the current month, which is wrong.
        when(repository.save(any())).thenAnswer(inv -> {
            BudgetSettlementRecord r = inv.getArgument(0);
            assertThat(r.period())
                    .as("settlement must use the ticket period, not the clock")
                    .isEqualTo("2026-11");
            return SettlementWriteResult.INSERTED;
        });

        BudgetLedger ledger = ledger();
        BudgetTicket ticket = new BudgetTicket("r-late", "vk-a", "2026-11", "bv1");

        ledger.settleNew(ticket, result(100L));
    }

    @Test
    void cross_month_ticket_does_not_increment_next_month_bucket() {
        when(repository.save(any())).thenReturn(SettlementWriteResult.INSERTED);

        BudgetLedger ledger = ledger();
        BudgetTicket novemberTicket =
                new BudgetTicket("r-nov", "vk-a", "2026-11", "bv1");
        ledger.settleNew(novemberTicket, result(100L));

        PeriodBucket nov = cache.bucketFor("vk-a", "2026-11");
        PeriodBucket dec = cache.bucketFor("vk-a", "2026-12");

        assertThat(nov.persistedAmount()).isEqualTo(100L);
        assertThat(dec.persistedAmount()).isZero();
    }

    // ---------- helpers ----------

    private BudgetEnforcer enforcerAt(String isoTimestamp) {
        Clock clock = Clock.fixed(Instant.parse(isoTimestamp), ZoneOffset.UTC);
        BudgetLedger ledger = mock(BudgetLedger.class);
        when(ledger.getState()).thenReturn(BudgetLedgerState.HEALTHY);
        return new BudgetEnforcer(
                registry, cache, keyStateRegistry, ledger,
                properties.getBudget(), clock);
    }

    private BudgetLedger ledger() {
        BudgetLedger l = new BudgetLedger(repository, cache, keyStateRegistry, queue, properties);
        l.loadFromDatabase();
        return l;
    }

    private SettlementResult result(Long cost) {
        return new SettlementResult(cost, "pv1",
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL);
    }
}