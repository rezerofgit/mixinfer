package com.mixinfer.metering.budget;

import org.junit.jupiter.api.Test;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BudgetCacheTest {

    private final BudgetCache cache = new BudgetCache();

    @Test
    void should_create_bucket_on_demand() {
        PeriodBucket b = cache.bucketFor("vk-a", "2026-11");
        assertThat(b).isNotNull();
        assertThat(cache.trackedSize()).isEqualTo(1);
    }

    @Test
    void should_return_same_bucket_for_same_key() {
        PeriodBucket first = cache.bucketFor("vk-a", "2026-11");
        PeriodBucket second = cache.bucketFor("vk-a", "2026-11");
        assertThat(second).isSameAs(first);
    }

    @Test
    void should_return_different_buckets_for_different_keys() {
        PeriodBucket a = cache.bucketFor("vk-a", "2026-11");
        PeriodBucket b = cache.bucketFor("vk-b", "2026-11");
        PeriodBucket c = cache.bucketFor("vk-a", "2026-12");

        assertThat(a).isNotSameAs(b);
        assertThat(a).isNotSameAs(c);
        assertThat(b).isNotSameAs(c);
        assertThat(cache.trackedSize()).isEqualTo(3);
    }

    @Test
    void should_return_same_bucket_under_concurrent_access() throws Exception {
        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        @SuppressWarnings("unchecked")
        Future<PeriodBucket>[] futures = new Future[threads];

        for (int i = 0; i < threads; i++) {
            Callable<PeriodBucket> task = () -> cache.bucketFor("vk-x", "2026-11");
            futures[i] = pool.submit(task);
        }

        PeriodBucket reference = futures[0].get();
        for (Future<PeriodBucket> f : futures) {
            assertThat(f.get()).isSameAs(reference);
        }
        pool.shutdown();

        assertThat(cache.trackedSize()).isEqualTo(1);
    }

    // ---------- BudgetKey value semantics (exercised via the cache) ----------

    @Test
    void budget_key_should_be_structural() {
        BudgetKey a = new BudgetKey("vk-a", "2026-11");
        BudgetKey b = new BudgetKey("vk-a", "2026-11");
        BudgetKey c = new BudgetKey("vk-a", "2026-12");

        assertThat(a).isEqualTo(b).hasSameHashCodeAs(b);
        assertThat(a).isNotEqualTo(c);
    }

    @Test
    void budget_key_should_reject_null_fields() {
        assertThatThrownBy(() -> new BudgetKey(null, "2026-11"))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new BudgetKey("vk-a", null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void budget_key_should_reject_blank_fields() {
        assertThatThrownBy(() -> new BudgetKey(" ", "2026-11"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BudgetKey("vk-a", " "))
                .isInstanceOf(IllegalArgumentException.class);
    }
}