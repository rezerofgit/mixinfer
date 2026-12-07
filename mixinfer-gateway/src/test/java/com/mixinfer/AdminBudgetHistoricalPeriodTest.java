package com.mixinfer;

import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-005 decision 12 boundary: only the current UTC month can be queried
 * in V0.4.1. Historical months return 400 {@code unsupported_period}
 * rather than a fake zero snapshot.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AdminBudgetHistoricalPeriodTest {

    static MockWebServer upstream;

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate restTemplate;

    @DynamicPropertySource
    static void overrideProperties(DynamicPropertyRegistry registry) throws IOException {
        upstream = new MockWebServer();
        upstream.start();
        String base = upstream.url("/v1").toString().replaceAll("/$", "");

        registry.add("mixinfer.providers[0].name", () -> "openai-compatible");
        registry.add("mixinfer.providers[0].base-url", () -> base);
        registry.add("mixinfer.providers[0].api-key", () -> "k");
        registry.add("mixinfer.routes[0].model", () -> "gpt-4o-mini");
        registry.add("mixinfer.routes[0].targets[0].provider", () -> "openai-compatible");

        registry.add("mixinfer.storage.sqlite.path",
                () -> System.getProperty("java.io.tmpdir")
                        + "/mixinfer-historical-" + UUID.randomUUID() + ".db");

        registry.add("mixinfer.admin.api-key", () -> "sk-admin-test");

        registry.add("mixinfer.virtual-keys[0].id", () -> "vk_a");
        registry.add("mixinfer.virtual-keys[0].name", () -> "a");
        registry.add("mixinfer.virtual-keys[0].key", () -> "sk-a");
        registry.add("mixinfer.virtual-keys[0].budget.microcents-per-month",
                () -> 1_000_000_000L);
    }

    @AfterAll
    static void stop() throws IOException {
        if (upstream != null) upstream.shutdown();
    }

    @Test
    void historical_period_returns_400_unsupported() {
        ResponseEntity<String> r = adminGet(
                "/admin/budget/status?virtualKeyId=vk_a&period=2020-01");

        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(r.getBody()).contains("unsupported_period");
    }

    @Test
    void historical_period_in_summary_returns_400() {
        ResponseEntity<String> r = adminGet(
                "/admin/budget/summary?period=2020-01");

        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(r.getBody()).contains("unsupported_period");
    }

    @Test
    void current_period_explicitly_passed_is_allowed() {
        String current = com.mixinfer.metering.budget.BudgetPeriod.current();
        ResponseEntity<String> r = adminGet(
                "/admin/budget/status?virtualKeyId=vk_a&period=" + current);

        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void omitted_period_uses_current_month() {
        ResponseEntity<String> r = adminGet(
                "/admin/budget/status?virtualKeyId=vk_a");

        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody())
                .contains("\"period\":\""
                        + com.mixinfer.metering.budget.BudgetPeriod.current() + "\"");
    }

    @Test
    void invalid_format_still_returns_400_with_different_code() {
        // Malformed input is still 400 but with invalid_period, so
        // clients can distinguish "bad syntax" from "valid but unsupported".
        ResponseEntity<String> r = adminGet(
                "/admin/budget/status?virtualKeyId=vk_a&period=2020-1");

        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(r.getBody()).contains("invalid_period");
    }

    private ResponseEntity<String> adminGet(String path) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth("sk-admin-test");
        return restTemplate.exchange(
                "http://localhost:" + port + path,
                HttpMethod.GET,
                new HttpEntity<>(headers),
                String.class);
    }
}