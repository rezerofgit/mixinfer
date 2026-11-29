package com.mixinfer.metering.budget;

import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory cache of {@link PeriodBucket}s keyed by {@link BudgetKey}
 * (ADR-005 decision 3).
 *
 * <p>Buckets are created on demand via {@link ConcurrentHashMap#computeIfAbsent}
 * so two threads requesting the same key always observe the same instance.
 * Old buckets are not evicted in V0.4.1 (ADR-005 decision 13): the cache is
 * bounded by the number of configured virtual keys and the number of months
 * they have been active, which is small in a single-instance deployment.
 */
@Component
public class BudgetCache {

    private final ConcurrentHashMap<BudgetKey, PeriodBucket> buckets =
            new ConcurrentHashMap<>();

    /** Returns the bucket for {@code (virtualKeyId, period)}, creating it if absent. */
    public PeriodBucket bucketFor(String virtualKeyId, String period) {
        return bucketFor(new BudgetKey(virtualKeyId, period));
    }

    /** Returns the bucket for {@code key}, creating it if absent. */
    public PeriodBucket bucketFor(BudgetKey key) {
        return buckets.computeIfAbsent(key, k -> new PeriodBucket());
    }

    /** Visible for testing: number of tracked buckets. */
    int trackedSize() {
        return buckets.size();
    }
}