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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BudgetEnforcerTest {

    private static final Instant T0 = Instant.parse("2026-11-15T10:00:00Z");

    VirtualKeyRegistry registry;
    BudgetCache cache;
    BudgetKeyStateRegistry keyStateRegistry;
    BudgetLedger ledger;
    MixInferProperties.BudgetSettings settings;
    BudgetEnforcer enforcer;

    @BeforeEach
    void setUp() {
        registry = mock(VirtualKeyRegistry.class);
        cache = new BudgetCache();
        keyStateRegistry = new BudgetKeyStateRegistry();
        ledger = mock(BudgetLedger.class);
        settings = new MixInferProperties.BudgetSettings();
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        enforcer = new BudgetEnforcer(registry, cache, keyStateRegistry, ledger, settings, clock);
    }

    // ---------- no budget ----------

    @Test
    void should_allow_key_without_budget() {
        VirtualKey vk = VirtualKey.builder().id("vk-a").name("a").key("sk-a").build();
        when(registry.findById("vk-a")).thenReturn(Optional.of(vk));

        BudgetDecision d = enforcer.check("vk-a", "req-1");

        assertThat(d).isInstanceOf(BudgetDecision.Allowed.class);
        assertThat(((BudgetDecision.Allowed) d).ticket()).isNull();
    }

    @Test
    void should_allow_unknown_key() {
        when(registry.findById("nope")).thenReturn(Optional.empty());

        BudgetDecision d = enforcer.check("nope", "req-1");

        assertThat(d).isInstanceOf(BudgetDecision.Allowed.class);
        assertThat(((BudgetDecision.Allowed) d).ticket()).isNull();
    }

    // ---------- zero budget ----------

    @Test
    void zero_budget_rejects_every_request() {
        stubVk("vk-a", new Budget(0L, "bv1"));
        when(ledger.getState()).thenReturn(BudgetLedgerState.HEALTHY);

        BudgetDecision d = enforcer.check("vk-a", "req-1");

        assertThat(d).isInstanceOf(BudgetDecision.Exceeded.class);
    }

    // ---------- threshold ----------

    @Test
    void should_allow_when_effective_below_budget() {
        stubVk("vk-a", new Budget(1000L, "bv1"));
        when(ledger.getState()).thenReturn(BudgetLedgerState.HEALTHY);

        BudgetDecision d = enforcer.check("vk-a", "req-1");

        assertThat(d).isInstanceOf(BudgetDecision.Allowed.class);
        BudgetTicket ticket = ((BudgetDecision.Allowed) d).ticket();
        assertThat(ticket).isNotNull();
        assertThat(ticket.requestId()).isEqualTo("req-1");
        assertThat(ticket.virtualKeyId()).isEqualTo("vk-a");
        assertThat(ticket.period()).isEqualTo("2026-11");
        assertThat(ticket.budgetVersion()).isEqualTo("bv1");
    }

    @Test
    void should_reject_when_effective_equals_budget() {
        stubVk("vk-a", new Budget(100L, "bv1"));
        when(ledger.getState()).thenReturn(BudgetLedgerState.HEALTHY);
        PeriodBucket bucket = cache.bucketFor("vk-a", "2026-11");
        bucket.withLock(() -> bucket.applyPersisted(100L));

        BudgetDecision d = enforcer.check("vk-a", "req-1");

        assertThat(d).isInstanceOf(BudgetDecision.Exceeded.class);
    }

    @Test
    void should_reject_when_effective_exceeds_budget() {
        stubVk("vk-a", new Budget(100L, "bv1"));
        when(ledger.getState()).thenReturn(BudgetLedgerState.HEALTHY);
        PeriodBucket bucket = cache.bucketFor("vk-a", "2026-11");
        bucket.withLock(() -> bucket.applyPersisted(150L));

        BudgetDecision d = enforcer.check("vk-a", "req-1");

        assertThat(d).isInstanceOf(BudgetDecision.Exceeded.class);
    }

    @Test
    void should_report_retry_after_pointing_to_next_month() {
        stubVk("vk-a", new Budget(100L, "bv1"));
        when(ledger.getState()).thenReturn(BudgetLedgerState.HEALTHY);
        PeriodBucket bucket = cache.bucketFor("vk-a", "2026-11");
        bucket.withLock(() -> bucket.applyPersisted(100L));

        BudgetDecision.Exceeded d = (BudgetDecision.Exceeded) enforcer.check("vk-a", "req-1");

        // T0 = 2026-11-15T10:00Z; next month = 2026-12-01T00:00Z.
        // Diff ≈ 15.6 days. Assert > 1 day and < 16 days.
        assertThat(d.retryAfter().toSeconds()).isGreaterThan(86_400L);
        assertThat(d.retryAfter().toSeconds()).isLessThan(16L * 86_400L);
    }

    // ---------- key quarantine ----------

    @Test
    void should_reject_quarantined_key() {
        stubVk("vk-a", new Budget(1000L, "bv1"));
        keyStateRegistry.quarantine("vk-a");

        BudgetDecision d = enforcer.check("vk-a", "req-1");

        assertThat(d).isInstanceOf(BudgetDecision.Unavailable.class);
    }

    // ---------- ledger state ----------

    @Test
    void should_reject_when_ledger_unavailable() {
        stubVk("vk-a", new Budget(1000L, "bv1"));
        when(ledger.getState()).thenReturn(BudgetLedgerState.UNAVAILABLE);

        BudgetDecision d = enforcer.check("vk-a", "req-1");

        assertThat(d).isInstanceOf(BudgetDecision.Unavailable.class);
    }

    @Test
    void should_allow_degraded_when_permissive() {
        stubVk("vk-a", new Budget(1000L, "bv1"));
        when(ledger.getState()).thenReturn(BudgetLedgerState.DEGRADED);
        settings.setDegradedMode(MixInferProperties.BudgetSettings.DegradedMode.PERMISSIVE);

        BudgetDecision d = enforcer.check("vk-a", "req-1");

        assertThat(d).isInstanceOf(BudgetDecision.Allowed.class);
    }

    @Test
    void should_reject_degraded_when_strict() {
        stubVk("vk-a", new Budget(1000L, "bv1"));
        when(ledger.getState()).thenReturn(BudgetLedgerState.DEGRADED);
        settings.setDegradedMode(MixInferProperties.BudgetSettings.DegradedMode.STRICT);

        BudgetDecision d = enforcer.check("vk-a", "req-1");

        assertThat(d).isInstanceOf(BudgetDecision.Unavailable.class);
    }

    // ---------- active counter ----------

    @Test
    void should_increment_active_counter_on_admission() {
        stubVk("vk-a", new Budget(1000L, "bv1"));
        when(ledger.getState()).thenReturn(BudgetLedgerState.HEALTHY);

        enforcer.check("vk-a", "req-1");

        PeriodBucket bucket = cache.bucketFor("vk-a", "2026-11");
        assertThat(bucket.activeTicketCount()).isEqualTo(1);
    }

    @Test
    void should_not_increment_on_rejection() {
        stubVk("vk-a", new Budget(0L, "bv1"));
        when(ledger.getState()).thenReturn(BudgetLedgerState.HEALTHY);

        enforcer.check("vk-a", "req-1");

        PeriodBucket bucket = cache.bucketFor("vk-a", "2026-11");
        assertThat(bucket.activeTicketCount()).isZero();
    }

    // ---------- recordSettlementSafely ----------

    @Test
    void recordSettlementSafely_null_ticket_is_noop() {
        enforcer.recordSettlementSafely(null, result(10L));
        verify(ledger, never()).settleNew(any(), any());
    }

    @Test
    void recordSettlementSafely_delegates_to_ledger() {
        BudgetTicket t = new BudgetTicket("req-1", "vk-a", "2026-11", "bv1");
        SettlementResult s = result(10L);

        enforcer.recordSettlementSafely(t, s);

        verify(ledger).settleNew(t, s);
    }

    @Test
    void recordSettlementSafely_swallows_ledger_exception() {
        BudgetTicket t = new BudgetTicket("req-1", "vk-a", "2026-11", "bv1");
        SettlementResult s = result(10L);
        doThrow(new RuntimeException("boom")).when(ledger).settleNew(t, s);

        // Must not throw.
        enforcer.recordSettlementSafely(t, s);
    }

    // ---------- config validation ----------

    @Test
    void validateConfig_rejects_non_positive_queue_capacity() {
        settings.setPendingQueueCapacity(0);
        assertThatThrownBy(enforcer::validateConfig)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("pending-queue-capacity");
    }

    @Test
    void validateConfig_rejects_non_positive_threshold() {
        settings.setPersistenceFailureThreshold(0);
        assertThatThrownBy(enforcer::validateConfig)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("persistence-failure-threshold");
    }

    // ---------- helpers ----------

    private void stubVk(String id, Budget budget) {
        VirtualKey vk = VirtualKey.builder()
                .id(id).name(id).key("sk-" + id).budget(budget).build();
        when(registry.findById(id)).thenReturn(Optional.of(vk));
    }

    private SettlementResult result(Long cost) {
        return new SettlementResult(cost, "pv1",
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL);
    }
}