package com.mixinfer.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Binds the {@code mixinfer.*} section of application.yml.
 */
@Data
@Component
@ConfigurationProperties(prefix = "mixinfer")
public class MixInferProperties {

    /** Client-facing API keys used to authenticate requests to MixInfer. */
    private List<ApiKeyConfig> apiKeys = new ArrayList<>();

    /** Client-facing virtual keys (V0.4+). Supersedes {@link #apiKeys}. */
    private List<VirtualKeyConfig> virtualKeys = new ArrayList<>();

    /** Upstream LLM providers available for routing. */
    private List<ProviderConfig> providers = new ArrayList<>();

    /** Mapping from logical model name to a provider. */
    private List<RouteConfig> routes = new ArrayList<>();

    /** Health tracking configuration for multi-endpoint routing. */
    private HealthConfig health = new HealthConfig();

    /** Admin API configuration. */
    private AdminConfig admin = new AdminConfig();

    /** Budget guard settings (V0.4.1, ADR-005 decision 11). */
    private BudgetSettings budget = new BudgetSettings();

    /**
     * A single client-facing API key.
     */
    @Data
    public static class ApiKeyConfig {
        private String key;
        private String name;
    }

    /**
     * Configuration for an upstream LLM provider.
     */
    @Data
    public static class ProviderConfig {
        private String name;

        /**
         * Provider implementation type. Defaults to "openai-compatible",
         * the only built-in implementation in V0.3.
         */
        private String type = "openai-compatible";

        private String baseUrl;
        private String apiKey;
        private List<String> models = new ArrayList<>();

        /** Per-model pricing entries. Empty means no pricing configured. */
        private List<PricingConfig> pricing = new ArrayList<>();

        /** Connect timeout in seconds. Default 5. */
        private int connectTimeoutSeconds = 5;

        /** Request timeout in seconds (non-streaming). Default 120. */
        private int requestTimeoutSeconds = 120;

        /** Idle timeout in seconds (streaming). Default 30. */
//        private int idleTimeoutSeconds = 30;
    }

    /**
     * Mapping from a logical model name to one or more upstream targets.
     */
    @Data
    public static class RouteConfig {

        private String model;

        /**
         * V0.3+ multi-target form. Declaration order serves as implicit
         * priority: targets are tried in the order listed. When present,
         * {@link #provider} is ignored.
         */
        private List<TargetConfig> targets = new ArrayList<>();

        /**
         * V0.1-V0.2 single-provider form. Kept for backward compatibility.
         * New configurations should use {@link #targets}.
         */
        private String provider;

        /**
         * Returns the effective target list, resolving the legacy
         * single-provider form into a one-element list.
         */
        public List<TargetConfig> resolveTargets() {
            if (!targets.isEmpty()) {
                return targets;
            }
            if (provider != null && !provider.isBlank()) {
                TargetConfig single = new TargetConfig();
                single.setProvider(provider);
                return List.of(single);
            }
            return List.of();
        }
    }

    /**
     * A single upstream target within a route.
     *
     * <p>V0.3.0 carries only the provider name. Future versions may add
     * weight, priority, or tags without changing the surrounding config shape.
     */
    @Data
    public static class TargetConfig {
        private String provider;
    }

    /**
     * Configuration for endpoint health tracking.
     *
     * <p>Health tracking is advisory: it reduces the probability of hitting
     * a known-bad endpoint but never makes routing decisions on its own.
     */
    @Data
    public static class HealthConfig {

        /** Whether health tracking is enabled. */
        private boolean enabled = true;

        /** Consecutive failures before an endpoint is marked unhealthy. */
        private int failureThreshold = 3;

        /** Seconds an unhealthy endpoint stays excluded before retry. */
        private int cooldownSeconds = 30;
    }

    /**
     * Configuration for a client-facing virtual key (V0.4+).
     *
     * <p>An explicit {@code id} is required; it identifies the key in usage
     * records and must remain stable across name changes and key rotation.
     */
    @Data
    public static class VirtualKeyConfig {
        private String id;
        private String name;
        private String key;
        private RateLimitPolicyConfig rateLimit;
        private BudgetConfig budget;
    }

    /**
     * Rate limit policy for a virtual key.
     */
    @Data
    public static class RateLimitPolicyConfig {
        /** Requests allowed per minute. Zero or negative disables rate limiting. */
        private int requestsPerMinute = 0;
    }

    /**
     * Pricing entry for a specific upstream model under a provider.
     *
     * <p>Prices are expressed in microcents (1 cent = 1,000,000 microcents),
     * per one million tokens, to avoid floating-point arithmetic.
     * {@code version} must be a stable, reproducible identifier so that
     * historical usage can be traced to a specific price table.
     */
    @Data
    public static class PricingConfig {
        private String upstreamModel;
        private String version;
        private long inputPricePerMillionMicrocents;
        private long outputPricePerMillionMicrocents;
    }

    /**
     * Admin API configuration.
     *
     * <p>When {@code apiKey} is blank, the /admin/** endpoints are disabled.
     * Never reuse a client-facing virtual key for admin access.
     */
    @Data
    public static class AdminConfig {
        private String apiKey;
    }

    /**
     * Budget configuration for a virtual key (ADR-005 decision 11).
     *
     * <p>{@code microcentsPerMonth} uses {@code Long} rather than
     * {@code long} to distinguish "not configured" (null) from
     * "configured as zero". Zero is a valid setting: it rejects every
     * request for this key.
     */
    @Data
    public static class BudgetConfig {
        private Long microcentsPerMonth;
    }

    /**
     * Budget guard settings (ADR-005 decision 11).
     *
     * <p>{@code degradedMode} controls how the ledger behaves while pending
     * settlements exist: {@code permissive} keeps admitting budget-checked
     * requests, {@code strict} fails closed. Per-key budget limits live on
     * {@link VirtualKeyConfig#budget} and are handled separately.
     */
    @Data
    public static class BudgetSettings {

        /** Behavior while pending settlements exist below the failure threshold. */
        private DegradedMode degradedMode = DegradedMode.PERMISSIVE;

        /** Maximum number of settlements waiting for retry. */
        private int pendingQueueCapacity = 1000;

        /** Consecutive PERSISTENCE_FAILED results before the ledger is UNAVAILABLE. */
        private int persistenceFailureThreshold = 3;

        /** ADR-005 decision 11: fails closed under DEGRADED when STRICT. */
        public enum DegradedMode {
            PERMISSIVE,
            STRICT
        }
    }
}
