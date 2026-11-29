package com.mixinfer.metering.budget;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PeriodBucketTest {

    @Test
    void should_start_at_zero() {
        PeriodBucket b = new PeriodBucket();
        assertThat(b.withLock(b::effective)).isZero();
        assertThat(b.persistedAmount()).isZero();
        assertThat(b.pendingAmount()).isZero();
        assertThat(b.unrecoverablePendingAmount()).isZero();
        assertThat(b.activeTicketCount()).isZero();
    }

    // ---------- state-transition table (ADR-005 decision 3) ----------

    @Test
    void should_apply_persisted() {
        PeriodBucket b = new PeriodBucket();
        b.withLock(() -> b.applyPersisted(100L));

        assertThat(b.persistedAmount()).isEqualTo(100L);
        assertThat(b.pendingAmount()).isZero();
        assertThat(b.withLock(b::effective)).isEqualTo(100L);
    }

    @Test
    void should_apply_pending() {
        PeriodBucket b = new PeriodBucket();
        b.withLock(() -> b.applyPending(100L));

        assertThat(b.persistedAmount()).isZero();
        assertThat(b.pendingAmount()).isEqualTo(100L);
        assertThat(b.withLock(b::effective)).isEqualTo(100L);
    }

    @Test
    void should_move_pending_to_persisted_without_changing_effective() {
        PeriodBucket b = new PeriodBucket();
        b.withLock(() -> b.applyPending(100L));
        long beforeEffective = b.withLock(b::effective);

        b.withLock(() -> b.movePendingToPersisted(100L));

        assertThat(b.persistedAmount()).isEqualTo(100L);
        assertThat(b.pendingAmount()).isZero();
        assertThat(b.withLock(b::effective)).isEqualTo(beforeEffective);
    }

    @Test
    void should_apply_unrecoverable() {
        PeriodBucket b = new PeriodBucket();
        b.withLock(() -> b.applyUnrecoverable(100L));

        assertThat(b.unrecoverablePendingAmount()).isEqualTo(100L);
        assertThat(b.withLock(b::effective)).isEqualTo(100L);
    }

    @Test
    void effective_should_be_sum_of_three_layers() {
        PeriodBucket b = new PeriodBucket();
        b.withLock(() -> {
            b.applyPersisted(10L);
            b.applyPending(20L);
            b.applyUnrecoverable(30L);
        });

        assertThat(b.withLock(b::effective)).isEqualTo(60L);
    }

    // ---------- activeTicketCount ----------

    @Test
    void should_increment_and_decrement_active() {
        PeriodBucket b = new PeriodBucket();
        b.withLock(b::incrementActive);
        b.withLock(b::incrementActive);
        assertThat(b.activeTicketCount()).isEqualTo(2);

        b.withLock(b::decrementActive);
        assertThat(b.activeTicketCount()).isEqualTo(1);
    }

    @Test
    void should_reject_decrement_below_zero() {
        PeriodBucket b = new PeriodBucket();
        assertThatThrownBy(() -> b.withLock(b::decrementActive))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("underflow");
    }

    // ---------- overflow ----------

    @Test
    void should_throw_on_overflow_in_apply_persisted() {
        PeriodBucket b = new PeriodBucket();
        b.withLock(() -> b.applyPersisted(Long.MAX_VALUE));

        assertThatThrownBy(() -> b.withLock(() -> b.applyPersisted(1L)))
                .isInstanceOf(ArithmeticException.class);
    }

    @Test
    void should_throw_on_overflow_in_effective() {
        PeriodBucket b = new PeriodBucket();
        b.withLock(() -> {
            b.applyPersisted(Long.MAX_VALUE);
            b.applyPending(1L);
        });

        assertThatThrownBy(() -> b.withLock(b::effective))
                .isInstanceOf(ArithmeticException.class);
    }

    @Test
    void should_throw_on_overflow_in_move_pending_to_persisted() {
        PeriodBucket b = new PeriodBucket();
        b.withLock(() -> b.applyPersisted(Long.MAX_VALUE));

        assertThatThrownBy(() -> b.withLock(() -> b.movePendingToPersisted(1L)))
                .isInstanceOf(ArithmeticException.class);
    }

    // ---------- concurrency ----------

    @Test
    void should_accumulate_correctly_under_concurrency() throws Exception {
        PeriodBucket b = new PeriodBucket();
        int threads = 16;
        int perThread = 500;
        long cost = 1L;

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);

        for (int t = 0; t < threads; t++) {
            pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        b.withLock(() -> b.applyPersisted(cost));
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }

        start.countDown();
        done.await();
        pool.shutdown();

        long expected = (long) threads * perThread;
        assertThat(b.withLock(b::effective)).isEqualTo(expected);
        assertThat(b.persistedAmount()).isEqualTo(expected);
    }
}