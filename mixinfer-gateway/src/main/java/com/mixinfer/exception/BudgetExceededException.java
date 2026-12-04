package com.mixinfer.exception;

import java.time.Duration;

/**
 * Thrown when a request is rejected by the monthly budget guard
 * (ADR-005 decision 10).
 *
 * <p>Carries the retry-after window and the amounts that produced the
 * rejection, so {@code GlobalExceptionHandler} can render both the header
 * and the diagnostic message without re-querying the ledger.
 */
public class BudgetExceededException extends MixInferException {

    private final Duration retryAfter;
    private final long budgetMicrocents;
    private final long spentMicrocents;

    public BudgetExceededException(String message,
                                   Duration retryAfter,
                                   long budgetMicrocents,
                                   long spentMicrocents) {
        super(message);
        this.retryAfter = retryAfter;
        this.budgetMicrocents = budgetMicrocents;
        this.spentMicrocents = spentMicrocents;
    }

    public Duration getRetryAfter() {
        return retryAfter;
    }

    public long getBudgetMicrocents() {
        return budgetMicrocents;
    }

    public long getSpentMicrocents() {
        return spentMicrocents;
    }
}