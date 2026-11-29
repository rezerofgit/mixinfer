package com.mixinfer.metering.budget;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class BudgetKeyStateRegistryTest {

    private final BudgetKeyStateRegistry registry = new BudgetKeyStateRegistry();

    @Test
    void should_default_to_active_for_unknown_key() {
        assertThat(registry.stateOf("vk-unknown")).isEqualTo(BudgetKeyState.ACTIVE);
    }

    @Test
    void should_transition_to_quarantined() {
        registry.quarantine("vk-a");
        assertThat(registry.stateOf("vk-a")).isEqualTo(BudgetKeyState.QUARANTINED);
    }

    @Test
    void should_not_affect_other_keys() {
        registry.quarantine("vk-a");
        assertThat(registry.stateOf("vk-b")).isEqualTo(BudgetKeyState.ACTIVE);
    }

    @Test
    void should_be_idempotent() {
        registry.quarantine("vk-a");
        registry.quarantine("vk-a");
        assertThat(registry.stateOf("vk-a")).isEqualTo(BudgetKeyState.QUARANTINED);
    }
}