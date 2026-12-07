package com.mixinfer.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mixinfer.auth.ApiKeyFilter;
import com.mixinfer.auth.VirtualKey;
import com.mixinfer.auth.VirtualKeyRegistry;
import com.mixinfer.converter.LlmToOpenAIConverter;
import com.mixinfer.converter.LlmToOpenAIStreamConverter;
import com.mixinfer.converter.OpenAIToLlmConverter;
import com.mixinfer.domain.*;
import com.mixinfer.exception.*;
import com.mixinfer.exception.MixInferException;
import com.mixinfer.metering.AttemptLog;
import com.mixinfer.metering.CostCalculator;
import com.mixinfer.metering.CostResult;
import com.mixinfer.metering.UsageRecorder;
import com.mixinfer.metering.budget.*;
import com.mixinfer.openai.OpenAIChatRequest;
import com.mixinfer.openai.OpenAIChatResponse;
import com.mixinfer.provider.LlmProvider;
import com.mixinfer.provider.LlmStream;
import com.mixinfer.provider.ProviderRegistry;
import com.mixinfer.provider.StreamingLlmProvider;
import com.mixinfer.ratelimit.RateLimiter;
import com.mixinfer.router.Endpoint;
import com.mixinfer.router.Pricing;
import com.mixinfer.router.RoutePlanner;
import com.mixinfer.router.RouteTarget;
import com.mixinfer.router.failure.FailureClassifier;
import com.mixinfer.router.failure.FailureType;
import com.mixinfer.router.health.EndpointHealthTracker;
import com.mixinfer.streaming.StreamingResponseWriter;
import com.mixinfer.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import com.mixinfer.exception.AdmissionUnavailableException;
import com.mixinfer.exception.BudgetExceededException;
import com.mixinfer.metering.budget.BudgetDecision;
import com.mixinfer.metering.budget.BudgetEnforcer;
import com.mixinfer.metering.budget.BudgetSettlementStatus;
import com.mixinfer.metering.budget.BudgetTicket;
import com.mixinfer.metering.budget.SettlementResult;

import java.io.IOException;
import java.time.Instant;
import java.util.List;

/**
 * Orchestrates the request pipeline:
 * convert -> route -> invoke upstream -> convert back.
 */
@Service
public class ChatCompletionService {

    private static final Logger log = LoggerFactory.getLogger(ChatCompletionService.class);

    private final OpenAIToLlmConverter inboundConverter;
    private final LlmToOpenAIConverter outboundConverter;
    private final LlmToOpenAIStreamConverter streamConverter;
    private final RoutePlanner routePlanner;
    private final ProviderRegistry providerRegistry;
    private final StreamingResponseWriter streamingWriter;
    private final UsageRecorder usageRecorder;
    private final EndpointHealthTracker healthTracker;
    private final FailureClassifier failureClassifier;
    private final ObjectMapper objectMapper;
    private final CostCalculator costCalculator;
    private final RateLimiter rateLimiter;
    private final VirtualKeyRegistry virtualKeyRegistry;
    private final BudgetEnforcer budgetEnforcer;   // null = budget guard disabled

    @Autowired
    public ChatCompletionService(OpenAIToLlmConverter inboundConverter,
                                 LlmToOpenAIConverter outboundConverter,
                                 LlmToOpenAIStreamConverter streamConverter,
                                 RoutePlanner routePlanner,
                                 ProviderRegistry providerRegistry,
                                 StreamingResponseWriter streamingWriter,
                                 UsageRecorder usageRecorder,
                                 EndpointHealthTracker healthTracker,
                                 FailureClassifier failureClassifier,
                                 ObjectMapper objectMapper,
                                 CostCalculator costCalculator,
                                 RateLimiter rateLimiter,
                                 VirtualKeyRegistry virtualKeyRegistry,
                                 BudgetEnforcer budgetEnforcer) {
        this.inboundConverter = inboundConverter;
        this.outboundConverter = outboundConverter;
        this.streamConverter = streamConverter;
        this.routePlanner = routePlanner;
        this.providerRegistry = providerRegistry;
        this.streamingWriter = streamingWriter;
        this.usageRecorder = usageRecorder;
        this.healthTracker = healthTracker;
        this.failureClassifier = failureClassifier;
        this.objectMapper = objectMapper;
        this.costCalculator = costCalculator;
        this.rateLimiter = rateLimiter;
        this.virtualKeyRegistry = virtualKeyRegistry;
        this.budgetEnforcer = budgetEnforcer;
    }

    /**
     * Test convenience constructor: budget guard disabled.
     *
     * <p>Production always uses the {@code @Autowired} constructor. Tests
     * that exercise routing, failover, or streaming without caring about
     * budgets use this overload so the existing fixtures do not need
     * to stub {@link BudgetEnforcer}.
     */
    ChatCompletionService(OpenAIToLlmConverter inboundConverter,
                          LlmToOpenAIConverter outboundConverter,
                          LlmToOpenAIStreamConverter streamConverter,
                          RoutePlanner routePlanner,
                          ProviderRegistry providerRegistry,
                          StreamingResponseWriter streamingWriter,
                          UsageRecorder usageRecorder,
                          EndpointHealthTracker healthTracker,
                          FailureClassifier failureClassifier,
                          ObjectMapper objectMapper,
                          CostCalculator costCalculator,
                          RateLimiter rateLimiter,
                          VirtualKeyRegistry virtualKeyRegistry) {
        this(inboundConverter, outboundConverter, streamConverter,
                routePlanner, providerRegistry, streamingWriter, usageRecorder,
                healthTracker, failureClassifier, objectMapper, costCalculator,
                rateLimiter, virtualKeyRegistry, null);
    }

    public OpenAIChatResponse handle(OpenAIChatRequest request) {
        Instant startedAt = Instant.now();
        String requestId = MDC.get(RequestIdFilter.MDC_KEY);
        String virtualKeyId = MDC.get(ApiKeyFilter.MDC_KEY);
        String model = request.getModel();

        enforceRateLimit(requestId, virtualKeyId, model, startedAt);

        // Convert before budget admission (ADR-005 decision 8 boundary fix):
        // a conversion failure is a client-side error that GlobalExceptionHandler
        // maps; no ticket exists yet, so no settlement is owed. This preserves
        // the "every ticket must be settled exactly once" invariant without
        // needing a synthetic UNKNOWN settlement for malformed requests.
        LlmRequest llmRequest = inboundConverter.toLlmRequest(request);

        BudgetTicket ticket = enforceBudget(requestId, virtualKeyId, model, startedAt);

        List<RouteTarget> ordered;
        try {
            ordered = routePlanner.plan(llmRequest.getModel());
        } catch (RuntimeException e) {
            recordFailure(requestId, virtualKeyId, model, startedAt,
                    "routing_failed", null);
            recordBudgetSettlement(ticket, unknownSettlement());
            throw e;
        }

        AttemptLog attempts = new AttemptLog();
        ProviderException lastError = null;
        Endpoint lastEndpoint = null;

        for (int i = 0; i < ordered.size(); i++) {
            Endpoint endpoint = ordered.get(i).getEndpoint();
            lastEndpoint = endpoint;
            boolean isLastAttempt = (i == ordered.size() - 1);

            try {
                log.info("Routing model={} to provider={} (attempt {}/{})",
                        model, endpoint.getProvider(), i + 1, ordered.size());

                LlmProvider provider = providerRegistry.get(endpoint.getProvider());
                LlmResponse llmResponse = provider.invoke(llmRequest, endpoint);

                healthTracker.recordSuccess(endpoint);
                attempts.recordSuccess(endpoint.getProvider(), endpoint.getId());

                CostResult cost = computeCost(endpoint, llmResponse);

                log.info("Upstream responded model={} upstreamModel={} tokens={} costMicrocents={}",
                        model, llmResponse.getModel(),
                        llmResponse.getUsage() == null
                                ? "n/a" : llmResponse.getUsage().getTotalTokens(),
                        cost == null ? "n/a" : cost.microcents());

                usageRecorder.record(UsageRecord.builder()
                        .requestId(requestId)
                        .virtualKeyId(virtualKeyId)
                        .model(model)
                        .provider(endpoint.getProvider())
                        .endpointId(endpoint.getId())
                        .upstreamModel(llmResponse.getModel())
                        .startedAt(startedAt)
                        .completedAt(Instant.now())
                        .providerReported(llmResponse.getUsage())
                        .costMicrocents(cost == null ? null : cost.microcents())
                        .pricingVersion(cost == null ? null : cost.pricingVersion())
                        .settlementStatus(UsageSettlementStatus.FINAL)
                        .usageSource(llmResponse.getUsage() != null
                                ? UsageSource.PROVIDER : UsageSource.NONE)
                        .success(true)
                        .attemptCount(attempts.size())
                        .attempts(attempts.toJson(objectMapper))
                        .build());

                recordBudgetSettlement(ticket, successSettlement(llmResponse, cost));

                return outboundConverter.toOpenAIResponse(llmResponse);

            } catch (ProviderException e) {
                FailureType failureType = failureClassifier.classify(e);

                if (!failureType.isFailoverable()) {
                    log.warn("Provider {} failed with non-failoverable type={}: {}",
                            endpoint.getProvider(), failureType, e.getMessage());
                    attempts.recordFailure(endpoint.getProvider(), endpoint.getId(),
                            failureType.name(), e.getMessage());
                    recordFailure(requestId, virtualKeyId, model, startedAt,
                            "non_failoverable_provider_error", attempts);
                    recordBudgetSettlement(ticket, unknownSettlement());
                    throw e;
                }

                healthTracker.recordFailure(endpoint);
                attempts.recordFailure(endpoint.getProvider(), endpoint.getId(),
                        failureType.name(), e.getMessage());
                log.warn("Provider {} failed (type={}, attempt {}/{}): {}",
                        endpoint.getProvider(), failureType, i + 1, ordered.size(),
                        e.getMessage());

                lastError = e;
                if (isLastAttempt) {
                    break;
                }
            }
        }

        log.warn("All {} endpoints failed for model={}", ordered.size(), model);

        usageRecorder.record(UsageRecord.builder()
                .requestId(requestId)
                .virtualKeyId(virtualKeyId)
                .model(model)
                .provider(lastEndpoint == null ? null : lastEndpoint.getProvider())
                .endpointId(lastEndpoint == null ? null : lastEndpoint.getId())
                .startedAt(startedAt)
                .completedAt(Instant.now())
                .settlementStatus(UsageSettlementStatus.UNKNOWN)
                .usageSource(UsageSource.NONE)
                .reason("all_endpoints_failed")
                .success(false)
                .attemptCount(attempts.size())
                .attempts(attempts.toJson(objectMapper))
                .build());

        recordBudgetSettlement(ticket, unknownSettlement());

        throw new ProviderException(
                "All " + ordered.size() + " endpoints failed for model " + model,
                lastError);
    }

    /**
     * Handles a streaming request end to end.
     *
     * <p>Pre-flight steps (conversion, routing, provider lookup) may throw
     * and are handled by {@code GlobalExceptionHandler} because the response
     * has not been committed yet. Once SSE headers are written, errors are
     * propagated as {@link IOException} and the container closes the connection.
     */
    public void handleStream(OpenAIChatRequest request, HttpServletResponse response)
            throws IOException {
        Instant startedAt = Instant.now();
        String requestId = MDC.get(RequestIdFilter.MDC_KEY);
        String virtualKeyId = MDC.get(ApiKeyFilter.MDC_KEY);
        String model = request.getModel();

        enforceRateLimit(requestId, virtualKeyId, model, startedAt);

        LlmRequest llmRequest = inboundConverter.toLlmRequest(request);

        BudgetTicket ticket = enforceBudget(requestId, virtualKeyId, model, startedAt);

        List<RouteTarget> ordered;
        try {
            ordered = routePlanner.plan(llmRequest.getModel());
        } catch (RuntimeException e) {
            recordFailure(requestId, virtualKeyId, model, startedAt,
                    "routing_failed", null);
            recordBudgetSettlement(ticket, unknownSettlement());
            throw e;
        }

        AttemptLog attempts = new AttemptLog();

        // Phase 1: open the upstream stream, with failover only before commit.
        LlmStream stream = null;
        Endpoint selected = null;
        ProviderException lastError = null;

        for (int i = 0; i < ordered.size(); i++) {
            Endpoint endpoint = ordered.get(i).getEndpoint();
            boolean isLastAttempt = (i == ordered.size() - 1);

            try {
                log.info("Streaming model={} via provider={} (attempt {}/{})",
                        model, endpoint.getProvider(), i + 1, ordered.size());

                StreamingLlmProvider provider = providerRegistry.getStreaming(endpoint.getProvider());
                stream = provider.invokeStream(llmRequest, endpoint);
                selected = endpoint;
                attempts.recordOpened(endpoint.getProvider(), endpoint.getId());
                break;

            } catch (ProviderException e) {
                FailureType failureType = failureClassifier.classify(e);

                if (!failureType.isFailoverable()) {
                    log.warn("Streaming open failed with non-failoverable type={}: {}",
                            failureType, e.getMessage());
                    attempts.recordFailure(endpoint.getProvider(), endpoint.getId(),
                            failureType.name(), e.getMessage());
                    recordFailure(requestId, virtualKeyId, model, startedAt,
                            "non_failoverable_provider_error", attempts);
                    recordBudgetSettlement(ticket, unknownSettlement());
                    throw e;
                }

                healthTracker.recordFailure(endpoint);
                attempts.recordFailure(endpoint.getProvider(), endpoint.getId(),
                        failureType.name(), e.getMessage());
                log.warn("Streaming open failed (type={}, attempt {}/{}): {}",
                        failureType, i + 1, ordered.size(), e.getMessage());

                lastError = e;
                if (isLastAttempt) {
                    break;
                }

            } catch (MixInferException e) {
                // ProviderException is a MixInferException subclass and is
                // caught above. This branch handles the remaining cases from
                // ProviderRegistry.getStreaming, chiefly "provider does not
                // support streaming". A different target would not help: the
                // route maps the model to a provider that cannot stream at
                // all, so we do not failover. Settle the ticket once and
                // surface the error.
                log.warn("Streaming not supported for provider={}: {}",
                        endpoint.getProvider(), e.getMessage());
                attempts.recordFailure(endpoint.getProvider(), endpoint.getId(),
                        "STREAMING_NOT_SUPPORTED", e.getMessage());
                recordFailure(requestId, virtualKeyId, model, startedAt,
                        "streaming_not_supported", attempts);
                recordBudgetSettlement(ticket, unknownSettlement());
                throw e;
            }
        }

        if (stream == null) {
            log.warn("All {} endpoints failed to open for model={}", ordered.size(), model);
            usageRecorder.record(UsageRecord.builder()
                    .requestId(requestId)
                    .virtualKeyId(virtualKeyId)
                    .model(model)
                    .startedAt(startedAt)
                    .completedAt(Instant.now())
                    .settlementStatus(UsageSettlementStatus.UNKNOWN)
                    .usageSource(UsageSource.NONE)
                    .reason("all_endpoints_failed")
                    .success(false)
                    .attemptCount(attempts.size())
                    .attempts(attempts.toJson(objectMapper))
                    .build());
            recordBudgetSettlement(ticket, unknownSettlement());
            throw new ProviderException(
                    "All " + ordered.size() + " endpoints failed to open for model " + model,
                    lastError);
        }

        // Phase 2: forward. No failover after this point.
        boolean responseCommitted = false;
        LlmUsage lastUsage = null;
        String upstreamModel = null;
        UsageSettlementStatus settlement = UsageSettlementStatus.PENDING;
        String reason = null;
        boolean success = false;
        CostResult finalCost = null;

        try {
            streamingWriter.prepare(response);
            responseCommitted = true;

            LlmStreamChunk chunk;
            while ((chunk = stream.next()) != null) {
                if (chunk.getUsage() != null) {
                    lastUsage = chunk.getUsage();
                }
                if (chunk.getModel() != null) {
                    upstreamModel = chunk.getModel();
                }
                try {
                    streamingWriter.writeData(response, streamConverter.toSseData(chunk));
                } catch (IOException e) {
                    log.info("Client disconnected while streaming, cancelling upstream");
                    settlement = UsageSettlementStatus.UNKNOWN;
                    reason = "client_disconnected";
                    throw new ClientDisconnectedException("client disconnected", e);
                }
            }
            streamingWriter.writeDone(response);

            settlement = lastUsage != null
                    ? UsageSettlementStatus.FINAL
                    : UsageSettlementStatus.UNKNOWN;
            success = true;
            healthTracker.recordSuccess(selected);
            log.info("Stream completed model={} tokens={}",
                    model, lastUsage == null ? "n/a" : lastUsage.getTotalTokens());

        } catch (ClientDisconnectedException e) {
            throw e;

        } catch (IOException e) {
            if (responseCommitted) {
                log.warn("Upstream stream failed mid-flight: {}", e.getMessage());
                settlement = lastUsage != null
                        ? UsageSettlementStatus.PARTIAL
                        : UsageSettlementStatus.UNKNOWN;
                reason = "upstream_stream_error";
                healthTracker.recordFailure(selected);
                tryWriteErrorEvent(response, e);
            } else {
                settlement = UsageSettlementStatus.UNKNOWN;
                reason = "upstream_open_failed";
            }
            throw e;

        } finally {
            stream.close();
            try {
                CostResult cost = computeCost(selected, upstreamModel, lastUsage);
                finalCost = cost;

                usageRecorder.record(UsageRecord.builder()
                        .requestId(requestId)
                        .virtualKeyId(virtualKeyId)
                        .model(model)
                        .provider(selected.getProvider())
                        .endpointId(selected.getId())
                        .upstreamModel(upstreamModel)
                        .startedAt(startedAt)
                        .completedAt(Instant.now())
                        .providerReported(lastUsage)
                        .costMicrocents(cost == null ? null : cost.microcents())
                        .pricingVersion(cost == null ? null : cost.pricingVersion())
                        .settlementStatus(settlement)
                        .usageSource(lastUsage != null ? UsageSource.PROVIDER : UsageSource.NONE)
                        .reason(reason)
                        .success(success)
                        .attemptCount(attempts.size())
                        .attempts(attempts.toJson(objectMapper))
                        .build());
            } catch (RuntimeException e) {
                log.warn("Usage settlement failed: {}", e.getMessage());
            }

            // Budget settlement is independent of usage settlement
            // (ADR-005 decision 8): a UsageRecorder failure must not skip
            // budget accounting, and vice versa.
            try {
                recordBudgetSettlement(ticket,
                        streamingSettlement(lastUsage, finalCost, settlement));
            } catch (RuntimeException e) {
                log.warn("Budget settlement failed: {}", e.getMessage());
            }
        }
    }

    /**
     * Records a usage record for a request that failed before or during
     * upstream invocation. Does not throw: settlement is best-effort.
     */
    private void recordFailure(String requestId,
                               String virtualKeyId,
                               String model,
                               Instant startedAt,
                               String reason,
                               AttemptLog attempts) {
        usageRecorder.record(UsageRecord.builder()
                .requestId(requestId)
                .virtualKeyId(virtualKeyId)
                .model(model)
                .startedAt(startedAt)
                .completedAt(Instant.now())
                .settlementStatus(UsageSettlementStatus.UNKNOWN)
                .usageSource(UsageSource.NONE)
                .reason(reason)
                .success(false)
                .attemptCount(attempts == null ? 0 : attempts.size())
                .attempts(attempts == null ? null : attempts.toJson(objectMapper))
                .build());
    }

    /**
     * Enforces the rate limit for the request's virtual key.
     *
     * <p>On rejection, records an UNKNOWN usage record with reason
     * {@code rate_limited} and throws {@link RateLimitExceededException}.
     * The record's {@code success} is false; no usage is settled.
     */
    private void enforceRateLimit(String requestId,
                                  String virtualKeyId,
                                  String model,
                                  Instant startedAt) {
        if (virtualKeyId == null) {
            return;
        }
        VirtualKey key = virtualKeyRegistry.findById(virtualKeyId).orElse(null);
        if (key == null || key.getRateLimit() == null) {
            return;
        }

        RateLimiter.Decision decision = rateLimiter.tryAcquire(virtualKeyId, key.getRateLimit());
        if (decision.admitted()) {
            return;
        }

        log.warn("Rate limit exceeded for virtualKeyId={} model={} retryAfter={}ms",
                virtualKeyId, model, decision.retryAfter().toMillis());

        usageRecorder.record(UsageRecord.builder()
                .requestId(requestId)
                .virtualKeyId(virtualKeyId)
                .model(model)
                .startedAt(startedAt)
                .completedAt(Instant.now())
                .settlementStatus(UsageSettlementStatus.UNKNOWN)
                .usageSource(UsageSource.NONE)
                .reason("rate_limited")
                .success(false)
                .attemptCount(0)
                .build());

        throw new RateLimitExceededException(
                "Rate limit exceeded for virtual key", decision.retryAfter());
    }

    /**
     * Performs budget admission (ADR-005 decision 10). Rate limit runs
     * before this method so budget lookups only happen for requests that
     * already passed the cheaper check.
     *
     * <p>Returns the ticket (possibly null when the key has no budget
     * configured). Throws {@link BudgetExceededException} or
     * {@link AdmissionUnavailableException} after recording a
     * best-effort {@link UsageRecord} with the matching reason.
     */
    private BudgetTicket enforceBudget(String requestId,
                                       String virtualKeyId,
                                       String model,
                                       Instant startedAt) {
        if (budgetEnforcer == null) {
            return null;
        }

        BudgetDecision decision = budgetEnforcer.check(virtualKeyId, requestId);

        if (decision instanceof BudgetDecision.Allowed allowed) {
            return allowed.ticket();
        }

        if (decision instanceof BudgetDecision.Exceeded exceeded) {
            log.warn("Budget exceeded virtualKeyId={} model={} spent={} budget={} period={}",
                    virtualKeyId, model, exceeded.spentMicrocents(),
                    exceeded.budgetMicrocents(), exceeded.period());

            recordBudgetRejection(requestId, virtualKeyId, model, startedAt,
                    "budget_exceeded");

            throw new BudgetExceededException(
                    "Monthly budget exceeded for virtual key",
                    exceeded.retryAfter(),
                    exceeded.budgetMicrocents(),
                    exceeded.spentMicrocents());
        }

        if (decision instanceof BudgetDecision.Unavailable unavailable) {
            log.warn("Budget admission unavailable virtualKeyId={} reason={}",
                    virtualKeyId, unavailable.reason());

            recordBudgetRejection(requestId, virtualKeyId, model, startedAt,
                    "admission_unavailable");

            throw new AdmissionUnavailableException(unavailable.reason());
        }

        throw new IllegalStateException("Unknown budget decision: " + decision);
    }

    /**
     * Best-effort {@link UsageRecord} for a budget rejection
     * (ADR-005 decision 10). No {@code budget_settlements} row is written
     * because nothing was charged.
     */
    private void recordBudgetRejection(String requestId,
                                       String virtualKeyId,
                                       String model,
                                       Instant startedAt,
                                       String reason) {
        usageRecorder.record(UsageRecord.builder()
                .requestId(requestId)
                .virtualKeyId(virtualKeyId)
                .model(model)
                .startedAt(startedAt)
                .completedAt(Instant.now())
                .settlementStatus(UsageSettlementStatus.UNKNOWN)
                .usageSource(UsageSource.NONE)
                .reason(reason)
                .success(false)
                .attemptCount(0)
                .build());
    }

    private void recordBudgetSettlement(BudgetTicket ticket, SettlementResult settlement) {
        if (budgetEnforcer == null || ticket == null) {
            return;
        }
        budgetEnforcer.recordSettlementSafely(ticket, settlement);
    }

    /**
     * Builds a settlement for a successful upstream response. Usage is
     * {@code FINAL} only when the upstream actually reported it; otherwise
     * {@code UNKNOWN} (ADR-005 decision 9).
     */
    private SettlementResult successSettlement(LlmResponse response, CostResult cost) {
        return new SettlementResult(
                cost == null ? null : cost.microcents(),
                cost == null ? null : cost.pricingVersion(),
                response.getUsage() != null ? UsageSource.PROVIDER : UsageSource.NONE,
                response.getUsage() != null
                        ? BudgetSettlementStatus.FINAL
                        : BudgetSettlementStatus.UNKNOWN);
    }

    /** Settlement used when the request terminates without computable cost. */
    private SettlementResult unknownSettlement() {
        return new SettlementResult(
                null, null, UsageSource.NONE, BudgetSettlementStatus.UNKNOWN);
    }

    /**
     * Builds a settlement for a streamed request from the values that the
     * streaming finally block has already computed. Maps
     * {@link UsageSettlementStatus} to {@link BudgetSettlementStatus}:
     * {@code PENDING} cannot occur here and is mapped to UNKNOWN so that
     * the ledger never sees a non-terminal status.
     */
    private SettlementResult streamingSettlement(LlmUsage lastUsage,
                                                 CostResult cost,
                                                 UsageSettlementStatus status) {
        BudgetSettlementStatus budgetStatus = switch (status) {
            case FINAL -> BudgetSettlementStatus.FINAL;
            case PARTIAL -> BudgetSettlementStatus.PARTIAL;
            case UNKNOWN, PENDING -> BudgetSettlementStatus.UNKNOWN;
        };
        return new SettlementResult(
                cost == null ? null : cost.microcents(),
                cost == null ? null : cost.pricingVersion(),
                lastUsage != null ? UsageSource.PROVIDER : UsageSource.NONE,
                budgetStatus);
    }

    private void tryWriteErrorEvent(HttpServletResponse response, IOException cause) {
        try {
            streamingWriter.writeError(response, "upstream_stream_error", cause.getMessage());
        } catch (IOException writeFailure) {
            // Client is already gone; nothing more to do.
            log.debug("Failed to write error event to client: {}", writeFailure.getMessage());
        }
    }

    /** Computes cost from a non-streaming response. */
    private CostResult computeCost(Endpoint endpoint, LlmResponse response) {
        if (endpoint.getPricing() == null || response.getModel() == null) {
            return null;
        }
        Pricing pricing = endpoint.getPricing().get(response.getModel());
        return costCalculator.calculate(response.getUsage(), pricing);
    }

    /** Computes cost from a streaming response. */
    private CostResult computeCost(Endpoint endpoint, String upstreamModel, LlmUsage usage) {
        if (endpoint.getPricing() == null || upstreamModel == null) {
            return null;
        }
        Pricing pricing = endpoint.getPricing().get(upstreamModel);
        return costCalculator.calculate(usage, pricing);
    }
}