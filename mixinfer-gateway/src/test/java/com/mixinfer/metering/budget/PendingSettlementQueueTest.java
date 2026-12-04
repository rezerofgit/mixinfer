package com.mixinfer.metering.budget;

import com.mixinfer.config.MixInferProperties;
import com.mixinfer.domain.UsageSource;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PendingSettlementQueueTest {

    @Test
    void should_offer_and_poll() {
        PendingSettlementQueue q = newQueue(2);
        BudgetTicket t = ticket("r1");
        SettlementResult s = result(10L);

        assertThat(q.offer(t, s)).isTrue();
        assertThat(q.size()).isEqualTo(1);

        PendingSettlementQueue.PendingSettlement got = q.poll();
        assertThat(got).isNotNull();
        assertThat(got.ticket()).isEqualTo(t);
        assertThat(got.settlement()).isEqualTo(s);
        assertThat(q.isEmpty()).isTrue();
    }

    @Test
    void should_return_false_when_full() {
        PendingSettlementQueue q = newQueue(1);
        q.offer(ticket("r1"), result(10L));

        assertThat(q.offer(ticket("r2"), result(10L))).isFalse();
    }

    @Test
    void should_reject_non_positive_capacity() {
        MixInferProperties p = new MixInferProperties();
        p.getBudget().setPendingQueueCapacity(0);

        assertThatThrownBy(() -> new PendingSettlementQueue(p))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("pending-queue-capacity");
    }

    @Test
    void poll_on_empty_returns_null() {
        PendingSettlementQueue q = newQueue(1);
        assertThat(q.poll()).isNull();
    }

    private PendingSettlementQueue newQueue(int capacity) {
        MixInferProperties p = new MixInferProperties();
        p.getBudget().setPendingQueueCapacity(capacity);
        return new PendingSettlementQueue(p);
    }

    private BudgetTicket ticket(String requestId) {
        return new BudgetTicket(requestId, "vk-a", "2026-11", "bv1");
    }

    private SettlementResult result(Long cost) {
        return new SettlementResult(cost, "pv1",
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL);
    }
}