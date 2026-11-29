package com.mixinfer.metering.budget;

import java.util.Objects;

/**
 * Admission ticket issued by {@code BudgetEnforcer} (ADR-005 decision 6).
 *
 * <p>Carries the request's ownership (which virtual key, which UTC month)
 * and the budget configuration fingerprint. Contains no reserved amount —
 * the ticket is not a pre-authorization.
 *
 * <p>{@code period} is fixed at admission time and is authoritative for
 * settlement. A request admitted on Nov 30 and settled on Dec 1 belongs
 * to period "2026-11", not "2026-12".
 */
public record BudgetTicket(
        String requestId,
        String virtualKeyId,
        String period,
        String budgetVersion
) {
    public BudgetTicket {
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(virtualKeyId, "virtualKeyId");
        Objects.requireNonNull(period, "period");
        Objects.requireNonNull(budgetVersion, "budgetVersion");
    }
}