package com.mixinfer.metering.budget;

/**
 * Terminal settlement status for the budget ledger (ADR-005 decision 8).
 *
 * <p>Intentionally distinct from {@link com.mixinfer.domain.UsageSettlementStatus}:
 * the latter carries {@code PENDING} for in-flight streaming requests, which must
 * never enter the budget ledger. Using a separate enum makes that requirement
 * checkable at compile time, in addition to the SQL CHECK constraint on
 * {@code budget_settlements.settlement_status}.
 */
public enum BudgetSettlementStatus {

    /** Full usage was reported and cost (if priced) is final. */
    FINAL,

    /** Only partial usage is available; cost reflects the known portion. */
    PARTIAL,

    /** Usage cannot be determined; cost is null. */
    UNKNOWN
}