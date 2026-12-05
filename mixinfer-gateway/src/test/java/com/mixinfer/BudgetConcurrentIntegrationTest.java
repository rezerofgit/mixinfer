package com.mixinfer;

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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end concurrency tests (ADR-005 acceptance criterion 10).
 *
 * <p>These do not assert a specific overrun cap — the ADR refuses to
 * commit to one. They verify that concurrent traffic against a budgeted
 * key never produces 5xx and that the ledger survives the race.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class BudgetConcurrentIntegrationTest {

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

        // Each successful upstream call produces cost = 100 microcents:
        // 1000 input tokens * 100_000 microcents/million / 1_000_000.
        registry.add("mixinfer.providers[0].pricing[0].upstream-model",
                () -> "gpt-4o-mini");
        registry.add("mixinfer.providers[0].pricing[0].version", () -> "test-v1");
        registry.add("mixinfer.providers[0].pricing[0].input-price-per-million-microcents",
                () -> 100_000L);
        registry.add("mixinfer.providers[0].pricing[0].output-price-per-million-microcents",
                () -> 0L);

        registry.add("mixinfer.storage.sqlite.path",
                () -> System.getProperty("java.io.tmpdir")
                        + "/mixinfer-concurrent-budget-" + UUID.randomUUID() + ".db");

        registry.add("mixinfer.virtual-keys[0].id", () -> "vk_limited");
        registry.add("mixinfer.virtual-keys[0].name", () -> "limited");
        registry.add("mixinfer.virtual-keys[0].key", () -> "sk-limited");
        registry.add("mixinfer.virtual-keys[0].budget.microcents-per-month",
                () -> 1000L);

        registry.add("mixinfer.virtual-keys[1].id", () -> "vk_zero");
        registry.add("mixinfer.virtual-keys[1].name", () -> "zero");
        registry.add("mixinfer.virtual-keys[1].key", () -> "sk-zero");
        registry.add("mixinfer.virtual-keys[1].budget.microcents-per-month",
                () -> 0L);
    }

    @AfterAll
    static void stop() throws IOException {
        if (upstream != null) upstream.shutdown();
    }

    // ---------- concurrent traffic against a limited budget ----------

    @Test
    void concurrent_requests_against_limited_budget_never_5xx() throws Exception {
        int threads = 20;
        // Pre-enqueue plenty of successful responses; the gateway may or
        // may not reach them depending on admission, so surplus is fine.
        for (int i = 0; i < threads + 5; i++) {
            upstream.enqueue(successResponse());
        }

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        List<ResponseEntity<String>> responses = new ArrayList<>();
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger rejections = new AtomicInteger();
        AtomicInteger others = new AtomicInteger();

        List<ResponseEntity<String>> sink = java.util.Collections
                .synchronizedList(responses);

        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    ResponseEntity<String> r = post("sk-limited");
                    sink.add(r);
                    if (r.getStatusCode().is2xxSuccessful()) {
                        successes.incrementAndGet();
                    } else if (r.getStatusCode().value() == 429) {
                        rejections.incrementAndGet();
                    } else {
                        others.incrementAndGet();
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        boolean completed = done.await(30, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertThat(completed).as("concurrent requests must finish within 30s").isTrue();

        // No 5xx and no other unexpected status. Every response is either
        // 200 or 429 (budget_exceeded).
        assertThat(others.get())
                .as("no status other than 200 or 429 should appear")
                .isZero();

        // At least one success (the budget is not zero) and the
        // remaining requests either succeeded (soft overrun) or were
        // rejected. This does not assert a specific split.
        assertThat(successes.get()).isGreaterThanOrEqualTo(1);
        assertThat(successes.get() + rejections.get()).isEqualTo(threads);
    }

    // ---------- concurrent traffic against zero budget ----------

    @Test
    void concurrent_requests_against_zero_budget_all_rejected() throws Exception {
        int threads = 10;

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger rejected = new AtomicInteger();
        AtomicInteger unexpected = new AtomicInteger();

        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    ResponseEntity<String> r = post("sk-zero");
                    if (r.getStatusCode() == HttpStatus.TOO_MANY_REQUESTS) {
                        rejected.incrementAndGet();
                    } else {
                        unexpected.incrementAndGet();
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        boolean completed = done.await(30, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertThat(completed).isTrue();
        assertThat(rejected.get()).isEqualTo(threads);
        assertThat(unexpected.get()).isZero();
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
                         "usage":{"prompt_tokens":1000,"completion_tokens":0,
                                  "total_tokens":1000}}
                        """);
    }
}