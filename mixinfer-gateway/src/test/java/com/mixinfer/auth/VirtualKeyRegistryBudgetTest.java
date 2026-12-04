package com.mixinfer.auth;

import com.mixinfer.config.MixInferProperties;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VirtualKeyRegistryBudgetTest {

    @Test
    void should_parse_budget_with_version() {
        MixInferProperties properties = new MixInferProperties();
        properties.setVirtualKeys(List.of(vkConfig("vk-a", 1000L)));

        VirtualKey vk = new VirtualKeyRegistry(properties).findById("vk-a").orElseThrow();

        assertThat(vk.getBudget()).isNotNull();
        assertThat(vk.getBudget().microcentsPerMonth()).isEqualTo(1000L);
        assertThat(vk.getBudget().version()).hasSize(64);
    }

    @Test
    void should_allow_null_budget() {
        MixInferProperties properties = new MixInferProperties();
        MixInferProperties.VirtualKeyConfig cfg = new MixInferProperties.VirtualKeyConfig();
        cfg.setId("vk-a");
        cfg.setName("a");
        cfg.setKey("sk-a");
        properties.setVirtualKeys(List.of(cfg));

        VirtualKey vk = new VirtualKeyRegistry(properties).findById("vk-a").orElseThrow();

        assertThat(vk.getBudget()).isNull();
    }

    @Test
    void should_allow_zero_budget() {
        MixInferProperties properties = new MixInferProperties();
        properties.setVirtualKeys(List.of(vkConfig("vk-a", 0L)));

        VirtualKey vk = new VirtualKeyRegistry(properties).findById("vk-a").orElseThrow();

        assertThat(vk.getBudget()).isNotNull();
        assertThat(vk.getBudget().microcentsPerMonth()).isZero();
    }

    @Test
    void should_fail_fast_on_negative_budget() {
        MixInferProperties properties = new MixInferProperties();
        properties.setVirtualKeys(List.of(vkConfig("vk-a", -1L)));

        assertThatThrownBy(() -> new VirtualKeyRegistry(properties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("non-negative");
    }

    @Test
    void should_fail_fast_on_pipe_in_id() {
        MixInferProperties properties = new MixInferProperties();
        MixInferProperties.VirtualKeyConfig cfg = new MixInferProperties.VirtualKeyConfig();
        cfg.setId("vk|a");
        cfg.setName("a");
        cfg.setKey("sk-a");
        properties.setVirtualKeys(List.of(cfg));

        assertThatThrownBy(() -> new VirtualKeyRegistry(properties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("must not contain");
    }

    @Test
    void should_fail_fast_on_newline_in_id() {
        MixInferProperties properties = new MixInferProperties();
        MixInferProperties.VirtualKeyConfig cfg = new MixInferProperties.VirtualKeyConfig();
        cfg.setId("vk\na");
        cfg.setName("a");
        cfg.setKey("sk-a");
        properties.setVirtualKeys(List.of(cfg));

        assertThatThrownBy(() -> new VirtualKeyRegistry(properties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("must not contain");
    }

    @Test
    void should_compute_budget_version_deterministically() {
        String v1 = new VirtualKeyRegistry(
                propsWith(List.of(vkConfig("vk-a", 1000L))))
                .findById("vk-a").orElseThrow().getBudget().version();
        String v2 = new VirtualKeyRegistry(
                propsWith(List.of(vkConfig("vk-a", 1000L))))
                .findById("vk-a").orElseThrow().getBudget().version();

        assertThat(v1).isEqualTo(v2);
    }

    private MixInferProperties propsWith(List<MixInferProperties.VirtualKeyConfig> keys) {
        MixInferProperties p = new MixInferProperties();
        p.setVirtualKeys(keys);
        return p;
    }

    private MixInferProperties.VirtualKeyConfig vkConfig(String id, long microcents) {
        MixInferProperties.VirtualKeyConfig cfg = new MixInferProperties.VirtualKeyConfig();
        cfg.setId(id);
        cfg.setName(id);
        cfg.setKey("sk-" + id);
        MixInferProperties.BudgetConfig b = new MixInferProperties.BudgetConfig();
        b.setMicrocentsPerMonth(microcents);
        cfg.setBudget(b);
        return cfg;
    }
}