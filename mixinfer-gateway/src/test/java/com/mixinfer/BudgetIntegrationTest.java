package com.mixinfer;

import com.mixinfer.domain.UsageRecord;
import com.mixinfer.metering.UsageRepository;
import com.mixinfer.metering.budget.BudgetRepository;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class BudgetIntegrationTest {

    static MockWebServer upstream;

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate restTemplate;

    @Autowired
    UsageRepository usageRepository;

    @Autowired
    BudgetRepository budgetRepository;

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
                        + "/mixinfer-budget-test-" + UUID.randomUUID() + ".db");

        // vk_budgeted has a small budget; vk_free has no budget.
        registry.add("mixinfer.virtual-keys[0].id", () -> "vk_budgeted");
        registry.add("mixinfer.virtual-keys[0].name", () -> "budgeted");
        registry.add("mixinfer.virtual-keys[0].key", () -> "sk-budgeted");
        registry.add("mixinfer.virtual-keys[0].budget.microcents-per-month",
                () -> 10_000L);

        registry.add("mixinfer.virtual-keys[1].id", () -> "vk_zero");
        registry.add("mixinfer.virtual-keys[1].name", () -> "zero");
        registry.add("mixinfer.virtual-keys[1].key", () -> "sk-zero");
        registry.add("mixinfer.virtual-keys[1].budget.microcents-per-month",
                () -> 0L);

        registry.add("mixinfer.virtual-keys[2].id", () -> "vk_free");
        registry.add("mixinfer.virtual-keys[2].name", () -> "free");
        registry.add("mixinfer.virtual-keys[2].key", () -> "sk-free");
    }

    @AfterAll
    static void stop() throws IOException {
        if (upstream != null) upstream.shutdown();
    }

    @Test
    void zero_budget_returns_429_and_does_not_call_upstream() {
        int requestsBefore = upstream.getRequestCount();

        ResponseEntity<String> response = post("sk-zero");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(response.getBody()).contains("budget_exceeded");
        assertThat(response.getHeaders().getFirst("Retry-After")).isNotNull();

        // No upstream call.
        assertThat(upstream.getRequestCount()).isEqualTo(requestsBefore);

        // UsageRecord with reason=budget_exceeded.
        String requestId = response.getHeaders().getFirst("X-MixInfer-Request-Id");
        UsageRecord record = usageRepository.findByRequestId(requestId).orElseThrow();
        assertThat(record.getReason()).isEqualTo("budget_exceeded");
        assertThat(record.isSuccess()).isFalse();

        // No budget_settlements row.
        assertThat(budgetRepository.findByRequestId(requestId)).isEmpty();
    }

    @Test
    void budgeted_key_records_settlement_on_success() {
        upstream.enqueue(successResponse());

        ResponseEntity<String> response = post("sk-budgeted");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        String requestId = response.getHeaders().getFirst("X-MixInfer-Request-Id");
        assertThat(budgetRepository.findByRequestId(requestId)).isPresent();
    }

    @Test
    void free_key_skips_budget_entirely() {
        upstream.enqueue(successResponse());

        ResponseEntity<String> response = post("sk-free");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        String requestId = response.getHeaders().getFirst("X-MixInfer-Request-Id");
        assertThat(budgetRepository.findByRequestId(requestId)).isEmpty();
    }

    // ---------- helpers ----------

    private ResponseEntity<String> post(String apiKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(apiKey);

        String body = """
                {"model":"gpt-4o-mini","messages":[{"role":"user","content":"hi"}]}
                """;

        return restTemplate.postForEntity(
                "http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(body, headers),
                String.class);
    }

    private MockResponse successResponse() {
        return new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"id":"c1","object":"chat.completion","created":1700000000,
                         "model":"gpt-4o-mini","choices":[{"index":0,
                         "message":{"role":"assistant","content":"hi"},
                         "finish_reason":"stop"}],
                         "usage":{"prompt_tokens":5,"completion_tokens":3,"total_tokens":8}}
                        """);
    }
}