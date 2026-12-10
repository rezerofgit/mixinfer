package com.mixinfer.metering.budget;

/**
 * Per-ticket settlement lifecycle state (ADR-005 decision 8).
 *
 * <p>Used by the ledger's per-requestId dedup map to guarantee exactly-once
 * settlement. The dedup entry is retained until the ticket reaches a state
 * whose retention rule permits release.
 *
 * <p>{@link #SETTLING} and {@link #RETRYING} are distinct on purpose. Only
 * a retry in progress keeps the ticket in the "pending" bucket that blocks
 * recovery from {@code DEGRADED / UNAVAILABLE}; a first-attempt settlement
 * in progress does not, because until it fails there is no pending amount
 * to account for. Conflating them would either strand DEGRADED while any
 * request is in flight (if SETTLING counted) or miss the retry race
 * (if RETRYING did not).
 */
public enum TicketState {

    /** Admission succeeded; first-attempt settlement has not started. */
    ACTIVE,

    /** First-attempt settlement is executing under the bucket lock. */
    SETTLING,

    /** Background retry is executing; a failure returns to PENDING. */
    RETRYING,

    /** Terminal: row is in the database. */
    PERSISTED,

    /** Intermediate: persistence failed, queued for retry. */
    PENDING,

    /** Terminal: queue full, amount lives only in {@code unrecoverablePendingAmount}. */
    UNRECOVERABLE,

    /** Terminal: idempotency conflict or amount overflow; key isolated. */
    QUARANTINED
}