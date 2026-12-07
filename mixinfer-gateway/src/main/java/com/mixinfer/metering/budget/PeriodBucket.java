package com.mixinfer.metering.budget;

import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Per-(virtualKeyId, period) amount container (ADR-005 decision 3).
 *
 * <p>Holds three amount layers and an active-ticket counter. Carries no
 * ledger or key state — those live in {@link BudgetLedgerState} (global)
 * and {@link BudgetKeyStateRegistry} (per key).
 *
 * <p><b>Locking contract.</b> Every read and every mutation of the amount
 * fields must happen inside {@link #withLock(Runnable)} or
 * {@link #withLock(Supplier)}. The class deliberately does not lock
 * internally: the ADR requires that a settlement's DB write and cache
 * update happen under the same critical section, and only the ledger
 * knows both sides. Amount-mutating methods and amount-reading methods
 * therefore document "must be called under lock" but do not enforce it.
 *
 * <p>Overflow on any arithmetic throws {@link ArithmeticException}. The
 * ledger catches that and transitions the owning key to QUARANTINED
 * (ADR-005 decision 4).
 */
public final class PeriodBucket {

    private final ReentrantLock lock = new ReentrantLock();

    private long persistedAmount;
    private long pendingAmount;
    private long unrecoverablePendingAmount;
    private int activeTicketCount;

    /** Runs {@code action} while holding the bucket lock. */
    public void withLock(Runnable action) {
        lock.lock();
        try {
            action.run();
        } finally {
            lock.unlock();
        }
    }

    /** Runs {@code action} while holding the bucket lock and returns its result. */
    public <T> T withLock(Supplier<T> action) {
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns {@code persisted + pending + unrecoverablePending}. Must be
     * called under lock. Throws {@link ArithmeticException} on overflow.
     */
    public long effective() {
        return Math.addExact(
                Math.addExact(persistedAmount, pendingAmount),
                unrecoverablePendingAmount);
    }

    /** Adds to {@code persistedAmount}. Must be called under lock. */
    public void applyPersisted(long cost) {
        persistedAmount = Math.addExact(persistedAmount, cost);
    }

    /** Adds to {@code pendingAmount}. Must be called under lock. */
    public void applyPending(long cost) {
        pendingAmount = Math.addExact(pendingAmount, cost);
    }

    /**
     * Moves {@code cost} from pending to persisted. {@link #effective()}
     * is unchanged. Must be called under lock.
     */
    public void movePendingToPersisted(long cost) {
        persistedAmount = Math.addExact(persistedAmount, cost);
        pendingAmount = Math.subtractExact(pendingAmount, cost);
    }

    /**
     * Moves {@code cost} from pending to unrecoverable. Used when a
     * settlement cannot be queued for retry (queue full, or retry
     * re-enqueue failed). {@link #effective()} is unchanged. Must be
     * called under lock.
     */
    public void movePendingToUnrecoverable(long cost) {
        pendingAmount = Math.subtractExact(pendingAmount, cost);
        unrecoverablePendingAmount = Math.addExact(unrecoverablePendingAmount, cost);
    }

    /** Adds to {@code unrecoverablePendingAmount}. Must be called under lock. */
    public void applyUnrecoverable(long cost) {
        unrecoverablePendingAmount = Math.addExact(unrecoverablePendingAmount, cost);
    }

    /** Increments the active-ticket counter. Must be called under lock. */
    public void incrementActive() {
        activeTicketCount = Math.incrementExact(activeTicketCount);
    }

    /**
     * Decrements the active-ticket counter. Must be called under lock.
     *
     * @throws IllegalStateException if the counter is already zero
     */
    public void decrementActive() {
        if (activeTicketCount <= 0) {
            throw new IllegalStateException("activeTicketCount underflow");
        }
        activeTicketCount--;
    }

    public long persistedAmount() {
        return persistedAmount;
    }

    public long pendingAmount() {
        return pendingAmount;
    }

    public long unrecoverablePendingAmount() {
        return unrecoverablePendingAmount;
    }

    public int activeTicketCount() {
        return activeTicketCount;
    }
}