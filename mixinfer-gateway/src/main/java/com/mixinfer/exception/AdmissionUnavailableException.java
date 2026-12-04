package com.mixinfer.exception;

/**
 * Thrown when budget admission cannot be performed reliably
 * (ADR-005 decision 10). Reasons include: the virtual key is
 * quarantined, the ledger is UNAVAILABLE, or the ledger is DEGRADED
 * under strict mode.
 *
 * <p>Distinguished from {@link BudgetExceededException}: this is a
 * fail-closed response to an internal problem, not a statement about
 * the key's remaining budget.
 */
public class AdmissionUnavailableException extends MixInferException {

    public AdmissionUnavailableException(String message) {
        super(message);
    }
}