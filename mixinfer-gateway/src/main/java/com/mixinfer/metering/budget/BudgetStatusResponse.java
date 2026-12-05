package com.mixinfer.metering.budget;

/**
 * Admin response for {@code GET /admin/budget/status} (ADR-005 decision 12).
 *
 * <p>Amounts are split into layers so that a {@code DEGRADED} ledger is
 * inspectable: {@code persistedAmount} is what the database holds,
 * {@code pendingAmount} is what the in-memory ledger has already charged
 * but has not yet persisted, {@code unrecoverablePendingAmount} is what
 * could not be queued at all. {@code effectiveSpent} is their sum, and is
 * what {@code remaining} is derived from.
 *
 * <p>{@code remaining} is {@code max(0, budgetMicrocents - effectiveSpent)};
 * an overrun never produces a negative value.
 *
 * <p>Counters {@code unpricedCount}, {@code unknownUsageCount} and
 * {@code partialUsageCount} are not mutually exclusive: a PARTIAL row with
 * no price counts in both {@code partialUsageCount} and {@code unpricedCount}.
 */
public record BudgetStatusResponse(
        String virtualKeyId,
        String period,
        long budgetMicrocents,
        long persistedAmount,
        long pendingAmount,
        long unrecoverablePendingAmount,
        long effectiveSpent,
        long remaining,
        String ledgerState,
        String keyState,
        long pendingSettlementCount,
        long unrecoverablePendingCount,
        long unpricedCount,
        long unknownUsageCount,
        long partialUsageCount
) {}