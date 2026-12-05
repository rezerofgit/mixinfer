package com.mixinfer.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mixinfer.auth.VirtualKeyRegistry;
import com.mixinfer.config.MixInferProperties;
import com.mixinfer.converter.LlmToOpenAIConverter;
import com.mixinfer.converter.LlmToOpenAIStreamConverter;
import com.mixinfer.converter.OpenAIToLlmConverter;
import com.mixinfer.domain.ContentPart;
import com.mixinfer.domain.LlmMessageDelta;
import com.mixinfer.domain.LlmRequest;
import com.mixinfer.domain.LlmStreamChunk;
import com.mixinfer.exception.AdmissionUnavailableException;
import com.mixinfer.exception.BudgetExceededException;
import com.mixinfer.exception.ProviderException;
import com.mixinfer.metering.CostCalculator;
import com.mixinfer.metering.UsageRecorder;
import com.mixinfer.metering.budget.BudgetDecision;
import com.mixinfer.metering.budget.BudgetEnforcer;
import com.mixinfer.metering.budget.BudgetTicket;
import com.mixinfer.metering.budget.SettlementResult;
import com.mixinfer.openai.OpenAIChatRequest;
import com.mixinfer.openai.OpenAIMessage;
import com.mixinfer.provider.LlmStream;
import com.mixinfer.provider.ProviderRegistry;
import com.mixinfer.provider.StreamingLlmProvider;
import com.mixinfer.ratelimit.InMemorySlidingWindowRateLimiter;
import com.mixinfer.router.Endpoint;
import com.mixinfer.router.RoutePlanner;
import com.mixinfer.router.failure.DefaultFailureClassifier;
import com.mixinfer.router.health.EndpointHealthTracker;
import com.mixinfer.streaming.StreamingResponseWriter;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ChatCompletionServiceStreamingBudgetTest {

    // ---------- budget rejection ----------

    @Test
    void budget_exceeded_streaming_rejects_before_upstream() throws IOException {
        AtomicInteger openCalls = new AtomicInteger();
        StreamingLlmProvider provider = streamingProvider(openCalls,
                () -> emptyStream());

        CapturingUsageRecorder recorder = new CapturingUsageRecorder();
        BudgetEnforcer enforcer = mock(BudgetEnforcer.class);
        when(enforcer.check(any(), any()))
                .thenReturn(new BudgetDecision.Exceeded(
                        1000L, 1000L, "2026-11", Duration.ofDays(15)));

        ChatCompletionService service = buildService(provider, recorder, enforcer);
        HttpServletResponse response = mockResponse();

        assertThatThrownBy(() -> service.handleStream(streamRequest(), response))
                .isInstanceOf(BudgetExceededException.class);

        assertThat(openCalls.get()).isZero();
        assertThat(recorder.records).hasSize(1);
        assertThat(recorder.records.get(0).getReason()).isEqualTo("budget_exceeded");
        verify(enforcer, never()).recordSettlementSafely(any(), any());
    }

    @Test
    void admission_unavailable_streaming_rejects_before_upstream() throws IOException {
        AtomicInteger openCalls = new AtomicInteger();
        StreamingLlmProvider provider = streamingProvider(openCalls,
                () -> emptyStream());

        CapturingUsageRecorder recorder = new CapturingUsageRecorder();
        BudgetEnforcer enforcer = mock(BudgetEnforcer.class);
        when(enforcer.check(any(), any()))
                .thenReturn(new BudgetDecision.Unavailable("ledger unavailable"));

        ChatCompletionService service = buildService(provider, recorder, enforcer);
        HttpServletResponse response = mockResponse();

        assertThatThrownBy(() -> service.handleStream(streamRequest(), response))
                .isInstanceOf(AdmissionUnavailableException.class);

        assertThat(openCalls.get()).isZero();
        assertThat(recorder.records.get(0).getReason()).isEqualTo("admission_unavailable");
    }

    // ---------- pre-stream-open failures ----------

    @Test
    void routing_failure_settles_ticket_once() throws IOException {
        StreamingLlmProvider provider = streamingProvider(
                new AtomicInteger(), () -> emptyStream());

        CapturingUsageRecorder recorder = new CapturingUsageRecorder();
        BudgetEnforcer enforcer = mock(BudgetEnforcer.class);
        BudgetTicket ticket = new BudgetTicket("req-1", "vk-a", "2026-11", "bv1");
        when(enforcer.check(any(), any()))
                .thenReturn(new BudgetDecision.Allowed(ticket));

        ChatCompletionService service = buildService(provider, recorder, enforcer);
        HttpServletResponse response = mockResponse();

        OpenAIChatRequest req = streamRequest();
        req.setModel("unknown-model");

        assertThatThrownBy(() -> service.handleStream(req, response))
                .isInstanceOf(com.mixinfer.exception.RoutingException.class);

        verify(enforcer, times(1)).recordSettlementSafely(any(), any(SettlementResult.class));
    }

    @Test
    void non_failoverable_provider_error_settles_ticket_once() throws IOException {
        StreamingLlmProvider provider = streamingProvider(new AtomicInteger(),
                () -> { throw new ProviderException("auth", 401); });

        CapturingUsageRecorder recorder = new CapturingUsageRecorder();
        BudgetEnforcer enforcer = mock(BudgetEnforcer.class);
        BudgetTicket ticket = new BudgetTicket("req-1", "vk-a", "2026-11", "bv1");
        when(enforcer.check(any(), any()))
                .thenReturn(new BudgetDecision.Allowed(ticket));

        ChatCompletionService service = buildService(provider, recorder, enforcer);
        HttpServletResponse response = mockResponse();

        assertThatThrownBy(() -> service.handleStream(streamRequest(), response))
                .isInstanceOf(ProviderException.class);

        verify(enforcer, times(1)).recordSettlementSafely(any(), any(SettlementResult.class));
    }

    @Test
    void all_endpoints_fail_to_open_settles_ticket_once() throws IOException {
        StreamingLlmProvider provider = streamingProvider(new AtomicInteger(),
                () -> { throw new ProviderException("boom", 500); });

        CapturingUsageRecorder recorder = new CapturingUsageRecorder();
        BudgetEnforcer enforcer = mock(BudgetEnforcer.class);
        BudgetTicket ticket = new BudgetTicket("req-1", "vk-a", "2026-11", "bv1");
        when(enforcer.check(any(), any()))
                .thenReturn(new BudgetDecision.Allowed(ticket));

        ChatCompletionService service = buildService(provider, recorder, enforcer);
        HttpServletResponse response = mockResponse();

        assertThatThrownBy(() -> service.handleStream(streamRequest(), response))
                .isInstanceOf(ProviderException.class);

        verify(enforcer, times(1)).recordSettlementSafely(any(), any(SettlementResult.class));
    }

    // ---------- post-open: normal completion ----------

    @Test
    void normal_stream_completion_settles_ticket_once() throws IOException {
        StreamingLlmProvider provider = streamingProvider(new AtomicInteger(),
                () -> streamWith(
                        chunk("hi", null),
                        chunk(null, "stop")));

        CapturingUsageRecorder recorder = new CapturingUsageRecorder();
        BudgetEnforcer enforcer = mock(BudgetEnforcer.class);
        BudgetTicket ticket = new BudgetTicket("req-1", "vk-a", "2026-11", "bv1");
        when(enforcer.check(any(), any()))
                .thenReturn(new BudgetDecision.Allowed(ticket));

        ChatCompletionService service = buildService(provider, recorder, enforcer);
        service.handleStream(streamRequest(), mockResponse());

        verify(enforcer, times(1)).recordSettlementSafely(any(), any(SettlementResult.class));
    }

    // ---------- post-open: client disconnect ----------

    @Test
    void client_disconnect_settles_ticket_once() throws IOException {
        StreamingLlmProvider provider = streamingProvider(new AtomicInteger(),
                () -> infiniteStream());

        CapturingUsageRecorder recorder = new CapturingUsageRecorder();
        BudgetEnforcer enforcer = mock(BudgetEnforcer.class);
        BudgetTicket ticket = new BudgetTicket("req-1", "vk-a", "2026-11", "bv1");
        when(enforcer.check(any(), any()))
                .thenReturn(new BudgetDecision.Allowed(ticket));

        ChatCompletionService service = buildService(provider, recorder, enforcer);

        HttpServletResponse response = mock(HttpServletResponse.class);
        ServletOutputStream out = mock(ServletOutputStream.class);
        when(response.getOutputStream()).thenReturn(out);
        doThrow(new IOException("broken pipe")).when(out).flush();

        assertThatThrownBy(() -> service.handleStream(streamRequest(), response))
                .isInstanceOf(IOException.class);

        verify(enforcer, times(1)).recordSettlementSafely(any(), any(SettlementResult.class));
    }

    // ---------- no budget ----------

    @Test
    void null_ticket_skips_budget_settlement() throws IOException {
        StreamingLlmProvider provider = streamingProvider(new AtomicInteger(),
                () -> streamWith(chunk("hi", "stop")));

        CapturingUsageRecorder recorder = new CapturingUsageRecorder();
        BudgetEnforcer enforcer = mock(BudgetEnforcer.class);
        when(enforcer.check(any(), any()))
                .thenReturn(new BudgetDecision.Allowed(null));

        ChatCompletionService service = buildService(provider, recorder, enforcer);
        service.handleStream(streamRequest(), mockResponse());

        verify(enforcer, never()).recordSettlementSafely(any(), any());
    }

    // ---------- helpers ----------

    private ChatCompletionService buildService(StreamingLlmProvider provider,
                                               UsageRecorder recorder,
                                               BudgetEnforcer enforcer) {
        ObjectMapper om = new ObjectMapper();
        MixInferProperties properties =
                ChatCompletionServiceTestFixtures.singleTargetProperties(provider.name());
        EndpointHealthTracker health = ChatCompletionServiceTestFixtures.noopHealth();
        RoutePlanner planner = ChatCompletionServiceTestFixtures.planner(properties, health);
        ProviderRegistry registry = new ProviderRegistry(
                properties, List.of(), List.of(provider));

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

    /**
     * Wraps a supplier of LlmStream into a StreamingLlmProvider with a
     * counter so tests can assert whether the upstream was opened.
     */
    private StreamingLlmProvider streamingProvider(AtomicInteger counter,
                                                   StreamSupplier supplier) {
        return new StreamingLlmProvider() {
            @Override
            public String name() {
                return "openai-compatible";
            }

            @Override
            public LlmStream invokeStream(LlmRequest request, Endpoint endpoint) {
                counter.incrementAndGet();
                return supplier.get();
            }
        };
    }

    @FunctionalInterface
    private interface StreamSupplier {
        LlmStream get();
    }

    private OpenAIChatRequest streamRequest() {
        OpenAIChatRequest r = new OpenAIChatRequest();
        r.setModel("gpt-4o-mini");
        r.setStream(true);
        r.setMessages(List.of(new OpenAIMessage("user", "hi")));
        return r;
    }

    private HttpServletResponse mockResponse() throws IOException {
        HttpServletResponse response = mock(HttpServletResponse.class);
        ServletOutputStream out = mock(ServletOutputStream.class);
        when(response.getOutputStream()).thenReturn(out);
        return response;
    }

    private LlmStream emptyStream() {
        return new LlmStream() {
            @Override
            public LlmStreamChunk next() {
                return null;
            }

            @Override
            public void close() {
            }
        };
    }

    private LlmStream streamWith(LlmStreamChunk... chunks) {
        return new LlmStream() {
            private int idx = 0;

            @Override
            public LlmStreamChunk next() {
                return idx < chunks.length ? chunks[idx++] : null;
            }

            @Override
            public void close() {
            }
        };
    }

    private LlmStream infiniteStream() {
        return new LlmStream() {
            @Override
            public LlmStreamChunk next() {
                return chunk("more", null);
            }

            @Override
            public void close() {
            }
        };
    }

    private LlmStreamChunk chunk(String content, String finishReason) {
        var b = LlmStreamChunk.builder()
                .id("c1").model("gpt-4o-mini").index(0);
        if (content != null) {
            b.delta(LlmMessageDelta.builder()
                    .content(List.of(new ContentPart.TextPart(content)))
                    .build());
        }
        if (finishReason != null) {
            b.finishReason(finishReason);
        }
        return b.build();
    }

    static final class CapturingUsageRecorder implements UsageRecorder {
        final List<com.mixinfer.domain.UsageRecord> records = new ArrayList<>();

        @Override
        public void record(com.mixinfer.domain.UsageRecord record) {
            records.add(record);
        }
    }
}