package com.mixinfer.metering.budget;

import java.util.Optional;

/**
 * Persistence for budget settlements (ADR-005 decision 1).
 *
 * <p><b>Single write entry.</b> Per ADR-005 decision 2, the repository does not
 * carry business semantics: it does not know whether the caller is a fresh
 * settlement or a pending retry. {@code BudgetLedger} owns two entries
 * ({@code settleNew}, {@code retryPending}) and both invoke {@link #save} here.
 * The distinction only affects how the ledger updates its in-memory cache, never
 * how the row is written.
 *
 * <p>Implementations must not throw for ordinary persistence failures; those are
 * surfaced as {@link SettlementWriteResult#PERSISTENCE_FAILED}.
 */
public interface BudgetRepository {

    /**
     * Attempts to insert a settlement row. If a row with the same
     * {@code request_id} already exists, compares the remaining fields and
     * returns {@code DUPLICATE_IDENTICAL} or {@code IDEMPOTENCY_CONFLICT}.
     * Never overwrites an existing row.
     */
    SettlementWriteResult save(BudgetSettlementRecord record);

    /** Returns the settlement for the given requestId, if present. */
    Optional<BudgetSettlementRecord> findByRequestId(String requestId);

    /**
     * Sum of {@code cost_microcents} for the given key and period.
     * Rows with null cost are excluded, not counted as zero.
     */
    long sumForPeriod(String virtualKeyId, String period);

    /**
     * Count of rows in the given key and period whose
     * {@code settlement_status} equals the given value.
     */
    long countByStatusForPeriod(String virtualKeyId, String period,
                                BudgetSettlementStatus status);

    /**
     * Count of rows where cost is null but usage is at least partially known
     * ({@code settlement_status IN ('FINAL','PARTIAL')}). Rows with
     * {@code UNKNOWN} status are counted by
     * {@link #countByStatusForPeriod(String, String, BudgetSettlementStatus)}
     * instead, and never appear here.
     */
    long countUnpricedForPeriod(String virtualKeyId, String period);
}