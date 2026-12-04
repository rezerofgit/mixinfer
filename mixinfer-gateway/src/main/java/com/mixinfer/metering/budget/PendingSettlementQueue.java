package com.mixinfer.metering.budget;

import com.mixinfer.config.MixInferProperties;
import org.springframework.stereotype.Component;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * Bounded queue of settlements awaiting retry (ADR-005 decision 5).
 *
 * <p>Capacity comes from {@code mixinfer.budget.pending-queue-capacity}.
 * When full, {@link #offer} returns {@code false}; the ledger interprets
 * that as the "unrecoverable" branch and moves the amount into
 * {@code unrecoverablePendingAmount} (ADR-005 decision 5).
 *
 * <p>Element identity is {@code (BudgetTicket, SettlementResult)} — the
 * retry task needs both to reconstruct the exact write it attempted.
 */
@Component
public class PendingSettlementQueue {

    private final BlockingQueue<PendingSettlement> queue;

    public PendingSettlementQueue(MixInferProperties properties) {
        int capacity = properties.getBudget().getPendingQueueCapacity();
        if (capacity <= 0) {
            throw new IllegalArgumentException(
                    "mixinfer.budget.pending-queue-capacity must be positive, got " + capacity);
        }
        this.queue = new ArrayBlockingQueue<>(capacity);
    }

    /** Attempts to enqueue. Returns {@code false} if the queue is full. */
    public boolean offer(BudgetTicket ticket, SettlementResult settlement) {
        return queue.offer(new PendingSettlement(ticket, settlement));
    }

    /** Non-blocking poll; returns {@code null} if empty. */
    public PendingSettlement poll() {
        return queue.poll();
    }

    public int size() {
        return queue.size();
    }

    public boolean isEmpty() {
        return queue.isEmpty();
    }

    /** A settlement waiting for retry. */
    public record PendingSettlement(BudgetTicket ticket, SettlementResult settlement) {
    }
}