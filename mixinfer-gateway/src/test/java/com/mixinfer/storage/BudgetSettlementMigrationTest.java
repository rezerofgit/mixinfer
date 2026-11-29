package com.mixinfer.storage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies that migration V5 (ADR-005 decision 1) creates the budget ledger
 * with the constraints the ADR requires.
 */
class BudgetSettlementMigrationTest {

    @TempDir
    Path tempDir;

    DataSource ds;
    JdbcTemplate jdbc;

    @BeforeEach
    void setUp() throws Exception {
        String dbPath = tempDir.resolve("test.db").toString();
        ds = new SqliteDataSourceConfig().dataSource(dbPath);
        jdbc = new JdbcTemplate(ds);
        new DatabaseInitializer(jdbc).initialize();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (ds instanceof AutoCloseable closeable) {
            closeable.close();
        }
    }

    @Test
    void should_create_budget_settlements_table() {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='budget_settlements'",
                Integer.class);
        assertThat(n).isEqualTo(1);
    }

    @Test
    void should_create_key_period_index() {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sqlite_master WHERE type='index' AND name='idx_budget_key_period'",
                Integer.class);
        assertThat(n).isEqualTo(1);
    }

    @Test
    void should_reject_pending_settlement_status() {
        assertThatThrownBy(() -> insert("req-1", "vk-1", "2026-11", 100L, "PROVIDER", "PENDING", "v1"))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void should_reject_negative_cost() {
        assertThatThrownBy(() -> insert("req-1", "vk-1", "2026-11", -1L, "PROVIDER", "FINAL", "v1"))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void should_accept_null_cost() {
        insert("req-1", "vk-1", "2026-11", null, "NONE", "UNKNOWN", "v1");
        assertThat(count()).isEqualTo(1);
    }

    @Test
    void should_accept_zero_cost() {
        // Zero is a known cost and must be permitted; null is unknown and is
        // a different semantic (ADR-005 decision 9).
        insert("req-1", "vk-1", "2026-11", 0L, "PROVIDER", "FINAL", "v1");
        assertThat(count()).isEqualTo(1);
    }

    @Test
    void should_accept_all_three_terminal_statuses() {
        insert("r1", "vk-1", "2026-11", 10L, "PROVIDER", "FINAL", "v1");
        insert("r2", "vk-1", "2026-11", 5L,  "PROVIDER", "PARTIAL", "v1");
        insert("r3", "vk-1", "2026-11", null, "NONE", "UNKNOWN", "v1");
        assertThat(count()).isEqualTo(3);
    }

    @Test
    void should_reject_duplicate_request_id() {
        insert("req-1", "vk-1", "2026-11", 100L, "PROVIDER", "FINAL", "v1");
        // Duplicate primary key without ON CONFLICT is rejected at insert.
        // (The repository's ON CONFLICT handling is tested separately.)
        assertThatThrownBy(() -> insert("req-1", "vk-1", "2026-11", 100L, "PROVIDER", "FINAL", "v1"))
                .isInstanceOf(DataAccessException.class);
    }

    private void insert(String requestId, String vkId, String period, Long cost,
                        String source, String status, String version) {
        jdbc.update("""
                INSERT INTO budget_settlements (
                    request_id, virtual_key_id, period, cost_microcents,
                    usage_source, settlement_status, budget_version, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                requestId, vkId, period, cost, source, status, version,
                System.currentTimeMillis());
    }

    private int count() {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM budget_settlements", Integer.class);
        return n == null ? 0 : n;
    }
}