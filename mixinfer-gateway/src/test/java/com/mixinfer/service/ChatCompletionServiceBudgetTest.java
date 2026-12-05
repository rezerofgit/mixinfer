package com.mixinfer.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mixinfer.auth.VirtualKeyRegistry;
import com.mixinfer.config.MixInferProperties;
import com.mixinfer.converter.LlmToOpenAIConverter;
import com.mixinfer.converter.LlmToOpenAIStreamConverter;
import com.mixinfer.converter.OpenAIToLlmConverter;
import com.mixinfer.domain.LlmRequest;
import com.mixinfer.domain.LlmResponse;
import com.mixinfer.domain.LlmUsage;
import com.mixinfer.domain.UsageRecord;
import com.mixinfer.exception.AdmissionUnavailableException;
import com.mixinfer.exception.BudgetExceededException;
import com.mixinfer.exception.ProviderException;
import com.mixinfer.metering.CostCalculator;
import com.mixinfer.metering.UsageRecorder;
import com.mixinfer.metering.budget.BudgetDecision;
import com.mixinfer.metering.budget.BudgetEnforcer;
import com.mixinfer.metering.budget.BudgetSettlementStatus;
import com.mixinfer.metering.budget.BudgetTicket;
import com.mixinfer.metering.budget.SettlementResult;
import com.mixinfer.openai.OpenAIChatRequest;
import com.mixinfer.openai.OpenAIMessage;
import com.mixinfer.provider.LlmProvider;
import com.mixinfer.provider.ProviderRegistry;
import com.mixinfer.ratelimit.InMemorySlidingWindowRateLimiter;
import com.mixinfer.router.Endpoint;
import com.mixinfer.router.RoutePlanner;
import com.mixinfer.router.failure.DefaultFailureClassifier;
import com.mixinfer.router.health.EndpointHealthTracker;
import com.mixinfer.streaming.StreamingResponseWriter;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChatCompletionServiceBudgetTest {

    // ---------- budget exceeded ----------

    @Test
    void should_throw_budget_exceeded_without_calling_provider() {
        AtomicInteger providerCalls = new AtomicInteger();
        LlmProvider provider = providerCounting(providerCalls);

        var recorder = new ChatCompletionServiceTestFixtures.CapturingUsageRecorder();
        BudgetEnforcer enforcer = mock(BudgetEnforcer.class);
        when(enforcer.check(any(), any()))
                .thenReturn(new BudgetDecision.Exceeded(
                        1000L, 1000L, "2026-11", Duration.ofDays(15)));

        ChatCompletionService service = buildService(provider, recorder, enforcer);

        assertThatThrownBy(() -> service.handle(request("gpt-4o-mini")))
                .isInstanceOf(BudgetExceededException.class);

        assertThat(providerCalls.get()).isZero();
        assertThat(recorder.records).hasSize(1);
        UsageRecord r = recorder.records.get(0);
        assertThat(r.getReason()).isEqualTo("budget_exceeded");
        assertThat(r.isSuccess()).isFalse();
        assertThat(r.getAttemptCount()).isZero();
        verify(enforcer, never()).recordSettlementSafely(any(), any());
    }

    @Test
    void should_throw_admission_unavailable_without_calling_provider() {
        AtomicInteger providerCalls = new AtomicInteger();
        LlmProvider provider = providerCounting(providerCalls);

        var recorder = new ChatCompletionServiceTestFixtures.CapturingUsageRecorder();
        BudgetEnforcer enforcer = mock(BudgetEnforcer.class);
        when(enforcer.check(any(), any()))
                .thenReturn(new BudgetDecision.Unavailable("ledger unavailable"));

        ChatCompletionService service = buildService(provider, recorder, enforcer);

        assertThatThrownBy(() -> service.handle(request("gpt-4o-mini")))
                .isInstanceOf(AdmissionUnavailableException.class);

        assertThat(providerCalls.get()).isZero();
        assertThat(recorder.records).hasSize(1);
        assertThat(recorder.records.get(0).getReason()).isEqualTo("admission_unavailable");
    }

    // ---------- success ----------

    @Test
    void should_record_settlement_on_success() {
        LlmProvider provider = providerReturning(LlmResponse.builder()
                .id("c1")
                .model("gpt-4o-mini")
                .choices(List.of())
                .usage(LlmUsage.builder()
                        .promptTokens(5).completionTokens(3).totalTokens(8).build())
                .build());

        var recorder = new ChatCompletionServiceTestFixtures.CapturingUsageRecorder();
        BudgetEnforcer enforcer = mock(BudgetEnforcer.class);
        BudgetTicket ticket = new BudgetTicket("req-1", "vk-a", "2026-11", "bv1");
        when(enforcer.check(any(), any()))
                .thenReturn(new BudgetDecision.Allowed(ticket));

        ChatCompletionService service = buildService(provider, recorder, enforcer);
        service.handle(request("gpt-4o-mini"));

        verify(enforcer).recordSettlementSafely(any(), any(SettlementResult.class));

        assertThat(recorder.records).hasSize(1);
        assertThat(recorder.records.get(0).isSuccess()).isTrue();
    }

    // ---------- no budget ----------

    @Test
    void should_skip_budget_when_ticket_is_null() {
        LlmProvider provider = providerReturning(LlmResponse.builder()
                .id("c1").model("gpt-4o-mini").choices(List.of()).build());

        var recorder = new ChatCompletionServiceTestFixtures.CapturingUsageRecorder();
        BudgetEnforcer enforcer = mock(BudgetEnforcer.class);
        when(enforcer.check(any(), any()))
                .thenReturn(new BudgetDecision.Allowed(null));

        ChatCompletionService service = buildService(provider, recorder, enforcer);
        service.handle(request("gpt-4o-mini"));

        verify(enforcer, never()).recordSettlementSafely(any(), any());
    }

    // ---------- routing failure ----------

    @Test
    void should_record_settlement_when_routing_fails() {
        LlmProvider provider = providerReturning(null);
        var recorder = new ChatCompletionServiceTestFixtures.CapturingUsageRecorder();
        BudgetEnforcer enforcer = mock(BudgetEnforcer.class);
        BudgetTicket ticket = new BudgetTicket("req-1", "vk-a", "2026-11", "bv1");
        when(enforcer.check(any(), any()))
                .thenReturn(new BudgetDecision.Allowed(ticket));

        ChatCompletionService service = buildService(provider, recorder, enforcer);

        assertThatThrownBy(() -> service.handle(request("unknown-model")))
                .isInstanceOf(com.mixinfer.exception.RoutingException.class);

        verify(enforcer).recordSettlementSafely(any(), any(SettlementResult.class));
    }

    // ---------- non-failoverable error ----------

    @Test
    void should_record_settlement_on_non_failoverable_provider_error() {
        LlmProvider provider = providerThrowing(new ProviderException("auth", 401));

        var recorder = new ChatCompletionServiceTestFixtures.CapturingUsageRecorder();
        BudgetEnforcer enforcer = mock(BudgetEnforcer.class);
        BudgetTicket ticket = new BudgetTicket("req-1", "vk-a", "2026-11", "bv1");
        when(enforcer.check(any(), any()))
                .thenReturn(new BudgetDecision.Allowed(ticket));

        ChatCompletionService service = buildService(provider, recorder, enforcer);

        assertThatThrownBy(() -> service.handle(request("gpt-4o-mini")))
                .isInstanceOf(ProviderException.class);

        verify(enforcer, times(1)).recordSettlementSafely(any(), any(SettlementResult.class));
    }

    // ---------- all endpoints failed ----------

    @Test
    void should_record_settlement_when_all_endpoints_fail() {
        LlmProvider provider = providerThrowing(new ProviderException("boom", 500));

        var recorder = new ChatCompletionServiceTestFixtures.CapturingUsageRecorder();
        BudgetEnforcer enforcer = mock(BudgetEnforcer.class);
        BudgetTicket ticket = new BudgetTicket("req-1", "vk-a", "2026-11", "bv1");
        when(enforcer.check(any(), any()))
                .thenReturn(new BudgetDecision.Allowed(ticket));

        ChatCompletionService service = buildService(provider, recorder, enforcer);

        assertThatThrownBy(() -> service.handle(request("gpt-4o-mini")))
                .isInstanceOf(ProviderException.class);

        verify(enforcer, times(1)).recordSettlementSafely(any(), any(SettlementResult.class));
    }

    // ---------- provider helpers ----------

    private LlmProvider providerCounting(AtomicInteger calls) {
        return new LlmProvider() {
            @Override public String name() { return "openai-compatible"; }
            @Override public LlmResponse invoke(LlmRequest r, Endpoint e) {
                calls.incrementAndGet();
                return null;
            }
        };
    }

    private LlmProvider providerReturning(LlmResponse response) {
        return new LlmProvider() {
            @Override public String name() { return "openai-compatible"; }
            @Override public LlmResponse invoke(LlmRequest r, Endpoint e) {
                return response;
            }
        };
    }

    private LlmProvider providerThrowing(RuntimeException ex) {
        return new LlmProvider() {
            @Override public String name() { return "openai-compatible"; }
            @Override public LlmResponse invoke(LlmRequest r, Endpoint e) {
                throw ex;
            }
        };
    }

    // ---------- service builder ----------

    private ChatCompletionService buildService(LlmProvider provider,
                                               UsageRecorder recorder,
                                               BudgetEnforcer enforcer) {
        ObjectMapper om = new ObjectMapper();
        MixInferProperties properties =
                ChatCompletionServiceTestFixtures.singleTargetProperties("openai-compatible");
        EndpointHealthTracker health = ChatCompletionServiceTestFixtures.noopHealth();
        RoutePlanner planner = ChatCompletionServiceTestFixtures.planner(properties, health);
        ProviderRegistry registry = new ProviderRegistry(
                properties, List.of(provider), List.of());

        return new ChatCompletionService(
                new OpenAIToLlmConverter(),
                new LlmToOpenAIConverter(),
                new LlmToOpenAIStreamConverter(om),
                planner,
                registry,
                new StreamingResponseWriter(om),
                recorder,
                health,
                new DefaultFailureClassifier(),
                om,
                new CostCalculator(),
                new InMemorySlidingWindowRateLimiter(),
                new VirtualKeyRegistry(properties),
                enforcer);
    }

    private OpenAIChatRequest request(String model) {
        OpenAIChatRequest r = new OpenAIChatRequest();
        r.setModel(model);
        r.setMessages(List.of(new OpenAIMessage("user", "hi")));
        return r;
    }
}