package com.mixinfer.metering.budget;

/**
 * Outcome of {@link BudgetRepository#save(BudgetSettlementRecord)} (ADR-005 decision 2).
 *
 * <p>Explicit result enum instead of a boolean: the four outcomes drive different
 * cache transitions in {@code BudgetLedger}, and a boolean cannot distinguish
 * "new insert" from "idempotent retry" from "conflict". The repository itself is
 * business-agnostic; how each result maps to cache updates depends on which
 * Ledger entry ({@code settleNew} vs {@code retryPending}) invoked the write.
 */
public enum SettlementWriteResult {

    /** First insert succeeded. */
    INSERTED,

    /** Row with this requestId already exists with identical fields. */
    DUPLICATE_IDENTICAL,

    /** Row with this requestId exists but fields differ; ledger integrity violated. */
    IDEMPOTENCY_CONFLICT,

    /** Persistence itself failed (DB unavailable, timeout, etc.). */
    PERSISTENCE_FAILED
}