package com.mixinfer.metering.budget;

import java.util.List;

/**
 * Admin response for {@code GET /admin/budget/summary} (ADR-005 decision 12).
 *
 * <p>Contains ledger-level health plus per-key rows. Intentionally omits
 * the per-key usage counters that {@code /status} exposes; those belong to
 * a single-key drill-down, not a fleet overview.
 *
 * <p>{@code idempotencyConflictCount} is a process-lifetime diagnostic
 * counter (ADR-005 decision 12) — it resets when the process restarts and
 * is not a historical figure.
 */
public record BudgetSummaryResponse(
        String period,
        String ledgerState,
        long idempotencyConflictCount,
        List<Row> keys
) {
    public record Row(
            String virtualKeyId,
            long budgetMicrocents,
            long persistedAmount,
            long pendingAmount,
            long unrecoverablePendingAmount,
            long effectiveSpent,
            long remaining,
            String keyState,
            long pendingSettlementCount,
            long unrecoverablePendingCount
    ) {}
}