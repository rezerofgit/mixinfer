package com.mixinfer.metering.budget;

import java.time.Duration;

/**
 * Outcome of {@link BudgetEnforcer#check} (ADR-005 decision 10).
 *
 * <ul>
 *   <li>{@link Allowed} — request may proceed; {@code ticket} is null
 *       when the key has no budget configured, and callers pass that null
 *       through to settlement (which is a no-op)</li>
 *   <li>{@link Exceeded} — monthly budget reached; caller maps to 429
 *       {@code budget_exceeded} with {@code Retry-After} from
 *       {@link Exceeded#retryAfter()}</li>
 *   <li>{@link Unavailable} — key quarantined, ledger unavailable, or
 *       degraded under strict mode; caller maps to 503
 *       {@code admission_unavailable}</li>
 * </ul>
 */
public sealed interface BudgetDecision {

    record Allowed(BudgetTicket ticket) implements BudgetDecision {
    }

    record Exceeded(long budgetMicrocents,
                    long spentMicrocents,
                    String period,
                    Duration retryAfter) implements BudgetDecision {
    }

    record Unavailable(String reason) implements BudgetDecision {
    }
}