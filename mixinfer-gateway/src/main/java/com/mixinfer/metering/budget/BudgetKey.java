package com.mixinfer.metering.budget;

import java.util.Objects;

/**
 * Composite key for {@link BudgetCache}: a virtual key combined with a
 * UTC month. Instances are value objects; equality is structural.
 */
public record BudgetKey(String virtualKeyId, String period) {

    public BudgetKey {
        Objects.requireNonNull(virtualKeyId, "virtualKeyId");
        Objects.requireNonNull(period, "period");
        if (virtualKeyId.isBlank()) {
            throw new IllegalArgumentException("virtualKeyId must not be blank");
        }
        if (period.isBlank()) {
            throw new IllegalArgumentException("period must not be blank");
        }
    }
}