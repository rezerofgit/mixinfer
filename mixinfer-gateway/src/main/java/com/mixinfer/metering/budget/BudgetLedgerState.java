package com.mixinfer.metering.budget;

/**
 * Global health of the budget ledger (ADR-005 decision 4).
 *
 * <p>Affects every virtual key that has a budget configured. Keys without
 * a budget are unaffected by this state.
 */
public enum BudgetLedgerState {

    /** No pending settlements; persistence channel is healthy. */
    HEALTHY,

    /** Pending settlements exist below the failure threshold. */
    DEGRADED,

    /** Persistence unavailable, startup load failed, or queue overflowed. */
    UNAVAILABLE
}