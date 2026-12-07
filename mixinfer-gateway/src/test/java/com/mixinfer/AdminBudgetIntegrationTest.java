package com.mixinfer;

import com.mixinfer.domain.UsageSource;
import com.mixinfer.metering.UsageRepository;
import com.mixinfer.metering.budget.BudgetRepository;
import com.mixinfer.metering.budget.BudgetSettlementStatus;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.*;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AdminBudgetIntegrationTest {

    static MockWebServer upstream;

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate restTemplate;

    @Autowired
    UsageRepository usageRepository;

    @Autowired
    BudgetRepository budgetRepository;

    @Autowired
    com.mixinfer.metering.budget.BudgetLedger ledger;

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
                        + "/mixinfer-admin-budget-" + UUID.randomUUID() + ".db");

        registry.add("mixinfer.admin.api-key", () -> "sk-admin-test");

        // Two budgeted keys and one free key.
        registry.add("mixinfer.virtual-keys[0].id", () -> "vk_big");
        registry.add("mixinfer.virtual-keys[0].name", () -> "big");
        registry.add("mixinfer.virtual-keys[0].key", () -> "sk-big");
        registry.add("mixinfer.virtual-keys[0].budget.microcents-per-month",
                () -> 1_000_000_000L);

        registry.add("mixinfer.virtual-keys[1].id", () -> "vk_small");
        registry.add("mixinfer.virtual-keys[1].name", () -> "small");
        registry.add("mixinfer.virtual-keys[1].key", () -> "sk-small");
        registry.add("mixinfer.virtual-keys[1].budget.microcents-per-month",
                () -> 100L);

        registry.add("mixinfer.virtual-keys[2].id", () -> "vk_free");
        registry.add("mixinfer.virtual-keys[2].name", () -> "free");
        registry.add("mixinfer.virtual-keys[2].key", () -> "sk-free");
        // No budget on vk_free.
    }

    @AfterAll
    static void stop() throws IOException {
        if (upstream != null) upstream.shutdown();
    }

    // ---------- status: shape and values ----------

    @Test
    void status_returns_configured_fields_for_budgeted_key() {
        seedSettlement("r_fields", "vk_big", currentPeriod(), 100L,
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL);

        ResponseEntity<String> response = adminGet(
                "/admin/budget/status?virtualKeyId=vk_big");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        String body = response.getBody();
        assertThat(body).contains("\"virtualKeyId\":\"vk_big\"");
        assertThat(body).contains("\"period\":\"" + currentPeriod() + "\"");
        assertThat(body).contains("\"budgetMicrocents\":1000000000");
        assertThat(body).contains("\"ledgerState\":\"HEALTHY\"");
        assertThat(body).contains("\"keyState\":\"ACTIVE\"");
        // No plaintext key must leak.
        assertThat(body).doesNotContain("sk-big");
    }

    @Test
    void status_reports_404_for_unknown_key() {
        ResponseEntity<String> response = adminGet(
                "/admin/budget/status?virtualKeyId=vk_does_not_exist");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void status_reports_404_for_key_without_budget() {
        ResponseEntity<String> response = adminGet(
                "/admin/budget/status?virtualKeyId=vk_free");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ---------- status: period validation ----------

    @Test
    void status_rejects_single_digit_month() {
        ResponseEntity<String> response = adminGet(
                "/admin/budget/status?virtualKeyId=vk_big&period=2026-1");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void status_rejects_out_of_range_month() {
        ResponseEntity<String> response = adminGet(
                "/admin/budget/status?virtualKeyId=vk_big&period=2026-13");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void status_rejects_non_numeric_month() {
        ResponseEntity<String> response = adminGet(
                "/admin/budget/status?virtualKeyId=vk_big&period=2026-AB");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void status_rejects_full_date_input() {
        ResponseEntity<String> response = adminGet(
                "/admin/budget/status?virtualKeyId=vk_big&period=2026-11-01");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void status_defaults_period_to_current_month_when_omitted() {
        ResponseEntity<String> response = adminGet(
                "/admin/budget/status?virtualKeyId=vk_big");
        assertThat(response.getBody()).contains("\"period\":\"" + currentPeriod() + "\"");
    }

    // ---------- summary ----------

    @Test
    void summary_lists_all_budgeted_keys() {
        ResponseEntity<String> response = adminGet("/admin/budget/summary");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        String body = response.getBody();
        assertThat(body).contains("\"virtualKeyId\":\"vk_big\"");
        assertThat(body).contains("\"virtualKeyId\":\"vk_small\"");
        assertThat(body).doesNotContain("\"virtualKeyId\":\"vk_free\"");
        assertThat(body).contains("\"ledgerState\":\"");
        assertThat(body).contains("\"idempotencyConflictCount\":");
        assertThat(body).doesNotContain("sk-big");
        assertThat(body).doesNotContain("sk-small");
    }

    // ---------- counters ----------

    @Test
    void status_reports_unpriced_and_unknown_usage_counts() {
        // unpriced: FINAL with null cost
        seedSettlement("r_unpriced", "vk_big", currentPeriod(), null,
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL);
        // unknown usage
        seedSettlement("r_unknown", "vk_big", currentPeriod(), null,
                UsageSource.NONE, BudgetSettlementStatus.UNKNOWN);
        // partial usage
        seedSettlement("r_partial", "vk_big", currentPeriod(), 10L,
                UsageSource.PROVIDER, BudgetSettlementStatus.PARTIAL);

        ResponseEntity<String> response = adminGet(
                "/admin/budget/status?virtualKeyId=vk_big");
        assertThat(response.getBody()).contains("\"unpricedCount\":1");
        assertThat(response.getBody()).contains("\"unknownUsageCount\":1");
        assertThat(response.getBody()).contains("\"partialUsageCount\":1");
    }

    @Test
    void status_remaining_never_negative() {
        seedSettlement("r_remaining", "vk_small", currentPeriod(), 500L,
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL);
        // persisted (500) > budget (100). remaining must be 0.

        ResponseEntity<String> response = adminGet(
                "/admin/budget/status?virtualKeyId=vk_small");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("\"remaining\":0");
    }

    // ---------- helpers ----------

    private ResponseEntity<String> adminGet(String path) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth("sk-admin-test");
        return restTemplate.exchange(
                "http://localhost:" + port + path,
                HttpMethod.GET,
                new HttpEntity<>(headers),
                String.class);
    }

    private void seedSettlement(String requestId, String vkId, String period,
                                Long cost, UsageSource source,
                                BudgetSettlementStatus status) {
        // Admin amounts now come from BudgetLedger.snapshot (cache), so seed
        // through the ledger's normal path: DB write + cache update happen
        // atomically. Direct repository writes bypass the cache and would
        // show as zero in /admin/budget/status.
        com.mixinfer.metering.budget.BudgetTicket ticket =
                new com.mixinfer.metering.budget.BudgetTicket(
                        requestId, vkId, period, "bv1");
        com.mixinfer.metering.budget.SettlementResult result =
                new com.mixinfer.metering.budget.SettlementResult(
                        cost, cost == null ? null : "pv1", source, status);
        ledger.settleNew(ticket, result);
    }

    private String currentPeriod() {
        return com.mixinfer.metering.budget.BudgetPeriod.current();
    }
}