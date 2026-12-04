package com.mixinfer.auth;

import com.mixinfer.metering.budget.Budget;
import com.mixinfer.ratelimit.RateLimitPolicy;
import lombok.Builder;
import lombok.Value;

/**
 * A client-facing virtual key: the governance subject for V0.4.
 *
 * <p>{@code id} is stable across name changes and key rotation, and is what
 * appears in usage records. The plaintext {@code key} is used for
 * authentication only and must not be stored in usage records or logged.
 *
 * <p>{@code budget} is null when no budget is configured for this key.
 * A non-null {@code budget} enables admission gating and produces a
 * {@code BudgetTicket} on every admitted request (ADR-005 decision 11).
 */
@Value
@Builder
public class VirtualKey {

    /** Stable internal identifier. Not a secret. */
    String id;

    /** Display name. */
    String name;

    /** Authentication secret presented by clients. Never logged. */
    String key;

    /** Rate limit policy. May be null (no limit). */
    RateLimitPolicy rateLimit;

    /** Budget configuration. May be null (no budget). */
    Budget budget;
}