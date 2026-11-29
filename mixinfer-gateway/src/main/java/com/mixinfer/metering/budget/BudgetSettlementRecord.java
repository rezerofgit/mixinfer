package com.mixinfer.metering.budget;

import com.mixinfer.domain.UsageSource;

import java.time.Instant;

/**
 * One terminal settlement row in {@code budget_settlements} (ADR-005 decision 1).
 *
 * <p>One client request produces at most one record, keyed by {@code requestId}.
 * {@code costMicrocents} is null when the cost cannot be computed (unpriced or
 * unknown usage); null never means zero. {@code period} is the UTC month taken
 * from the {@code BudgetTicket} at admission time, not from {@code createdAt}
 * (ADR-005 decision 6).
 */
public record BudgetSettlementRecord(
        String requestId,
        String virtualKeyId,
        String period,
        Long costMicrocents,
        String pricingVersion,
        UsageSource usageSource,
        BudgetSettlementStatus settlementStatus,
        String budgetVersion,
        Instant createdAt
) {}