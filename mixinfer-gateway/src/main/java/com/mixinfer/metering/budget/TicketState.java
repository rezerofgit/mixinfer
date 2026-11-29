package com.mixinfer.metering.budget;

/**
 * Per-ticket settlement lifecycle state (ADR-005 decision 8).
 *
 * <p>Used by the ledger's per-requestId dedup map to guarantee exactly-once
 * settlement. The dedup entry is retained until the ticket reaches a state
 * whose retention rule permits release:
 *
 * <ul>
 *   <li>{@code PENDING} — entry retained; only background retry may transition it</li>
 *   <li>{@code PERSISTED} — entry released; DB primary key handles re-entry</li>
 *   <li>{@code UNRECOVERABLE} — entry retained for the process lifetime</li>
 *   <li>{@code QUARANTINED} — entry retained for the process lifetime</li>
 * </ul>
 */
public enum TicketState {

    /** Admission succeeded; settlement has not started. */
    ACTIVE,

    /** Settlement is executing under the bucket lock. */
    SETTLING,

    /** Terminal: row is in the database. */
    PERSISTED,

    /** Intermediate: persistence failed, queued for retry. */
    PENDING,

    /** Terminal: queue full, amount lives only in {@code unrecoverablePendingAmount}. */
    UNRECOVERABLE,

    /** Terminal: idempotency conflict or amount overflow; key isolated. */
    QUARANTINED
}