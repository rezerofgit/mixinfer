package com.mixinfer.metering.budget;

import com.mixinfer.domain.UsageSource;

/**
 * Terminal settlement outcome passed into the ledger (ADR-005 decision 8).
 *
 * <p>Uses {@link BudgetSettlementStatus} rather than
 * {@link com.mixinfer.domain.UsageSettlementStatus} so that {@code PENDING}
 * cannot be represented here — the budget ledger only accepts terminal
 * settlements.
 *
 * <p>{@code costMicrocents == null} means "cannot compute", never "zero".
 * A null cost does not affect amounts; a zero cost adds zero.
 */
public record SettlementResult(
        Long costMicrocents,
        String pricingVersion,
        UsageSource usageSource,
        BudgetSettlementStatus settlementStatus
) {
    public SettlementResult {
        if (usageSource == null) {
            throw new IllegalArgumentException("usageSource must not be null");
        }
        if (settlementStatus == null) {
            throw new IllegalArgumentException("settlementStatus must not be null");
        }
        if (costMicrocents != null && costMicrocents < 0) {
            throw new IllegalArgumentException("costMicrocents must be non-negative");
        }
    }
}