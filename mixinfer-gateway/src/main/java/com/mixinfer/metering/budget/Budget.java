package com.mixinfer.metering.budget;

/**
 * Per-key budget configuration (ADR-005 decision 11).
 *
 * <p>Presence of a {@code Budget} on a
 * {@link com.mixinfer.auth.VirtualKey} means the key is budget-guarded.
 * Absence means no limit and no {@link BudgetTicket} is produced.
 *
 * <p>{@code microcentsPerMonth} is non-negative. {@code 0} is a
 * legitimate configuration meaning "reject every request" (ADR-005
 * decision 11). Null would represent "not configured", but the field is
 * primitive; absence is represented by the {@code VirtualKey} having a
 * null {@code budget} reference.
 *
 * <p>{@code version} is the fingerprint from
 * {@link BudgetVersionCalculator}, carried on every ticket and persisted
 * in {@code budget_settlements} for traceability.
 */
public record Budget(long microcentsPerMonth, String version) {

    public Budget {
        if (microcentsPerMonth < 0) {
            throw new IllegalArgumentException("microcentsPerMonth must be non-negative");
        }
        if (version == null || version.isBlank()) {
            throw new IllegalArgumentException("version must not be blank");
        }
    }
}