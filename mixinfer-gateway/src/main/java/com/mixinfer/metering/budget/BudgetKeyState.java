package com.mixinfer.metering.budget;

/**
 * Per-key integrity state (ADR-005 decision 4).
 *
 * <p>Isolated from {@link BudgetLedgerState}: a global persistence failure
 * does not quarantine individual keys, and an idempotency conflict on one
 * key does not bring down the ledger for others.
 */
public enum BudgetKeyState {

    /** Key is healthy; admission proceeds per budget and ledger state. */
    ACTIVE,

    /** Key is isolated; admission returns 503 until process restart. */
    QUARANTINED
}