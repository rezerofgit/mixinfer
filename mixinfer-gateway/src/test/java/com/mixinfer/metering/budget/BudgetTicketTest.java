package com.mixinfer.metering.budget;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BudgetTicketTest {

    @Test
    void should_hold_all_fields() {
        BudgetTicket t = new BudgetTicket("req-1", "vk-a", "2026-11", "bv1");

        assertThat(t.requestId()).isEqualTo("req-1");
        assertThat(t.virtualKeyId()).isEqualTo("vk-a");
        assertThat(t.period()).isEqualTo("2026-11");
        assertThat(t.budgetVersion()).isEqualTo("bv1");
    }

    @Test
    void should_be_structural() {
        BudgetTicket a = new BudgetTicket("req-1", "vk-a", "2026-11", "bv1");
        BudgetTicket b = new BudgetTicket("req-1", "vk-a", "2026-11", "bv1");
        assertThat(a).isEqualTo(b).hasSameHashCodeAs(b);
    }

    @Test
    void should_reject_null_fields() {
        assertThatThrownBy(() -> new BudgetTicket(null, "vk-a", "2026-11", "bv1"))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new BudgetTicket("req-1", null, "2026-11", "bv1"))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new BudgetTicket("req-1", "vk-a", null, "bv1"))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new BudgetTicket("req-1", "vk-a", "2026-11", null))
                .isInstanceOf(NullPointerException.class);
    }
}