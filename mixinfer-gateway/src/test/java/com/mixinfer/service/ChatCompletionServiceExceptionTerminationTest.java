package com.mixinfer.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mixinfer.auth.VirtualKeyRegistry;
import com.mixinfer.config.MixInferProperties;
import com.mixinfer.converter.LlmToOpenAIConverter;
import com.mixinfer.converter.LlmToOpenAIStreamConverter;
import com.mixinfer.converter.OpenAIToLlmConverter;
import com.mixinfer.domain.LlmRequest;
import com.mixinfer.domain.LlmResponse;
import com.mixinfer.exception.MixInferException;
import com.mixinfer.metering.CostCalculator;
import com.mixinfer.metering.budget.BudgetDecision;
import com.mixinfer.metering.budget.BudgetEnforcer;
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
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * P2-3: no admitted {@link BudgetTicket} may be left unsettled because
 * an exception surfaced after admission.
 *
 * <ul>
 *   <li>Conversion runs before admission, so a conversion failure
 *       produces no ticket and no settlement is owed.</li>
 *   <li>{@code ProviderRegistry.getStreaming} can throw
 *       {@link MixInferException} (not {@code ProviderException}) when
 *       the routed provider has no streaming implementation. The
 *       streaming open loop must catch it, settle the ticket once, and
 *       propagate.</li>
 * </ul>
 */
class ChatCompletionServiceExceptionTerminationTest {

    @Test
    void converter_failure_does_not_create_ticket() {
        BudgetEnforcer enforcer = mock(BudgetEnforcer.class);
        ChatCompletionService service = buildStreamingCapableService(enforcer);

        OpenAIChatRequest req = new OpenAIChatRequest();
        req.setModel("gpt-4o-mini");
        // messages intentionally null: OpenAIToLlmConverter NPEs on
        // source.getMessages().stream().

        assertThatThrownBy(() -> service.handle(req))
                .isInstanceOf(NullPointerException.class);

        verify(enforcer, never()).check(any(), any());
        verify(enforcer, never()).recordSettlementSafely(any(), any());
    }

    @Test
    void get_streaming_unsupported_settles_ticket_once() throws Exception {
        BudgetEnforcer enforcer = mock(BudgetEnforcer.class);
        BudgetTicket ticket = new BudgetTicket("req-1", "vk-a",
                com.mixinfer.metering.budget.BudgetPeriod.current(), "bv1");
        when(enforcer.check(any(), any()))
                .thenReturn(new BudgetDecision.Allowed(ticket));

        // No streaming provider registered: getStreaming throws MixInferException.
        ChatCompletionService service = buildServiceWithoutStreaming(enforcer);

        OpenAIChatRequest req = streamRequest();
        HttpServletResponse response = mock(HttpServletResponse.class);
        jakarta.servlet.ServletOutputStream out = mock(jakarta.servlet.ServletOutputStream.class);
        when(response.getOutputStream()).thenReturn(out);

        assertThatThrownBy(() -> service.handleStream(req, response))
                .isInstanceOf(MixInferException.class)
                .hasMessageContaining("does not support streaming");

        verify(enforcer, times(1)).recordSettlementSafely(any(), any(SettlementResult.class));
    }

    // ---------- helpers ----------

    private ChatCompletionService buildStreamingCapableService(BudgetEnforcer enforcer) {
        return buildService(enforcer, true);
    }

    private ChatCompletionService buildServiceWithoutStreaming(BudgetEnforcer enforcer) {
        return buildService(enforcer, false);
    }

    private ChatCompletionService buildService(BudgetEnforcer enforcer, boolean withStreaming) {
        ObjectMapper om = new ObjectMapper();
        MixInferProperties properties =
                ChatCompletionServiceTestFixtures.singleTargetProperties("openai-compatible");
        EndpointHealthTracker health = ChatCompletionServiceTestFixtures.noopHealth();
        RoutePlanner planner = ChatCompletionServiceTestFixtures.planner(properties, health);

        LlmProvider nonStreaming = new LlmProvider() {
            @Override
            public String name() {
                return "openai-compatible";
            }

            @Override
            public LlmResponse invoke(LlmRequest request, Endpoint endpoint) {
                return LlmResponse.builder()
                        .id("x").model("gpt-4o-mini").choices(List.of()).build();
            }
        };

        ProviderRegistry registry = withStreaming
                ? new ProviderRegistry(properties, List.of(nonStreaming),
                List.of(new com.mixinfer.provider.StreamingLlmProvider() {
                    @Override
                    public String name() {
                        return "openai-compatible";
                    }

                    @Override
                    public com.mixinfer.provider.LlmStream invokeStream(
                            LlmRequest request, Endpoint endpoint) {
                        return new com.mixinfer.provider.LlmStream() {
                            @Override
                            public com.mixinfer.domain.LlmStreamChunk next() {
                                return null;
                            }

                            @Override
                            public void close() {
                            }
                        };
                    }
                }))
                : new ProviderRegistry(properties, List.of(nonStreaming), List.of());

        return new ChatCompletionService(
                new OpenAIToLlmConverter(),
                new LlmToOpenAIConverter(),
                new LlmToOpenAIStreamConverter(om),
                planner,
                registry,
                new StreamingResponseWriter(om),
                r -> {},
                health,
                new DefaultFailureClassifier(),
                om,
                new CostCalculator(),
                new InMemorySlidingWindowRateLimiter(),
                new VirtualKeyRegistry(properties),
                enforcer);
    }

    private OpenAIChatRequest streamRequest() {
        OpenAIChatRequest r = new OpenAIChatRequest();
        r.setModel("gpt-4o-mini");
        r.setStream(true);
        r.setMessages(List.of(new OpenAIMessage("user", "hi")));
        return r;
    }
}