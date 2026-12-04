package com.mixinfer.metering.budget;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class BudgetVersionCalculatorTest {

    @Test
    void should_produce_64_hex_chars() {
        String version = BudgetVersionCalculator.of("vk-a", 1000L);
        assertThat(version).hasSize(64).matches("[0-9a-f]+");
    }

    @Test
    void should_be_deterministic() {
        String a = BudgetVersionCalculator.of("vk-a", 1000L);
        String b = BudgetVersionCalculator.of("vk-a", 1000L);
        assertThat(a).isEqualTo(b);
    }

    @Test
    void should_change_when_key_changes() {
        assertThat(BudgetVersionCalculator.of("vk-a", 1000L))
                .isNotEqualTo(BudgetVersionCalculator.of("vk-b", 1000L));
    }

    @Test
    void should_change_when_amount_changes() {
        assertThat(BudgetVersionCalculator.of("vk-a", 1000L))
                .isNotEqualTo(BudgetVersionCalculator.of("vk-a", 1001L));
    }

    @Test
    void should_accept_zero_amount() {
        assertThat(BudgetVersionCalculator.of("vk-a", 0L)).hasSize(64);
    }
}