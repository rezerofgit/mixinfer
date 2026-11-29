package com.mixinfer.storage;

import com.mixinfer.domain.UsageSource;
import com.mixinfer.metering.budget.BudgetSettlementRecord;
import com.mixinfer.metering.budget.BudgetSettlementStatus;
import com.mixinfer.metering.budget.SettlementWriteResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SqliteBudgetRepositoryTest {

    @TempDir
    Path tempDir;

    DataSource ds;
    SqliteBudgetRepository repo;

    @BeforeEach
    void setUp() throws Exception {
        String dbPath = tempDir.resolve("test.db").toString();
        ds = new SqliteDataSourceConfig().dataSource(dbPath);
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        new DatabaseInitializer(jdbc).initialize();
        repo = new SqliteBudgetRepository(jdbc);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (ds instanceof AutoCloseable c) {
            c.close();
        }
    }

    // ---------- save: four-state protocol ----------

    @Test
    void should_insert_new_record() {
        SettlementWriteResult result = repo.save(record("req-1", "vk-a", "2026-11", 100L,
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL, "bv1"));

        assertThat(result).isEqualTo(SettlementWriteResult.INSERTED);
        assertThat(repo.findByRequestId("req-1")).isPresent();
    }

    @Test
    void should_return_duplicate_identical_for_same_content() {
        BudgetSettlementRecord r = record("req-1", "vk-a", "2026-11", 100L,
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL, "bv1");
        repo.save(r);

        SettlementWriteResult second = repo.save(r);
        assertThat(second).isEqualTo(SettlementWriteResult.DUPLICATE_IDENTICAL);
    }

    @Test
    void should_return_idempotency_conflict_when_cost_differs() {
        repo.save(record("req-1", "vk-a", "2026-11", 100L,
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL, "bv1"));

        SettlementWriteResult conflict = repo.save(
                record("req-1", "vk-a", "2026-11", 200L,
                        UsageSource.PROVIDER, BudgetSettlementStatus.FINAL, "bv1"));

        assertThat(conflict).isEqualTo(SettlementWriteResult.IDEMPOTENCY_CONFLICT);
        // First record must not be overwritten.
        assertThat(repo.findByRequestId("req-1").orElseThrow().costMicrocents())
                .isEqualTo(100L);
    }

    @Test
    void should_return_idempotency_conflict_when_virtual_key_differs() {
        repo.save(record("req-1", "vk-a", "2026-11", 100L,
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL, "bv1"));

        SettlementWriteResult conflict = repo.save(
                record("req-1", "vk-b", "2026-11", 100L,
                        UsageSource.PROVIDER, BudgetSettlementStatus.FINAL, "bv1"));

        assertThat(conflict).isEqualTo(SettlementWriteResult.IDEMPOTENCY_CONFLICT);
    }

    @Test
    void should_return_idempotency_conflict_when_period_differs() {
        repo.save(record("req-1", "vk-a", "2026-11", 100L,
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL, "bv1"));

        SettlementWriteResult conflict = repo.save(
                record("req-1", "vk-a", "2026-12", 100L,
                        UsageSource.PROVIDER, BudgetSettlementStatus.FINAL, "bv1"));

        assertThat(conflict).isEqualTo(SettlementWriteResult.IDEMPOTENCY_CONFLICT);
    }

    @Test
    void should_return_idempotency_conflict_when_settlement_status_differs() {
        repo.save(record("req-1", "vk-a", "2026-11", 100L,
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL, "bv1"));

        SettlementWriteResult conflict = repo.save(
                record("req-1", "vk-a", "2026-11", 100L,
                        UsageSource.PROVIDER, BudgetSettlementStatus.PARTIAL, "bv1"));

        assertThat(conflict).isEqualTo(SettlementWriteResult.IDEMPOTENCY_CONFLICT);
    }

    @Test
    void should_return_persistence_failed_when_jdbc_throws() {
        JdbcTemplate broken = mock(JdbcTemplate.class);
        when(broken.update(anyString(), any(Object[].class)))
                .thenThrow(new DataAccessResourceFailureException("simulated"));

        SqliteBudgetRepository brokenRepo = new SqliteBudgetRepository(broken);

        SettlementWriteResult result = brokenRepo.save(
                record("req-1", "vk-a", "2026-11", 100L,
                        UsageSource.PROVIDER, BudgetSettlementStatus.FINAL, "bv1"));

        assertThat(result).isEqualTo(SettlementWriteResult.PERSISTENCE_FAILED);
    }

    @Test
    void should_treat_null_cost_as_distinct_from_zero_in_identity() {
        // Two saves with same requestId but different cost semantics:
        // one is zero, the other is null. This must be a conflict, not a
        // duplicate, because null and zero mean different things
        // (ADR-005 decision 9).
        repo.save(record("req-1", "vk-a", "2026-11", 0L,
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL, "bv1"));

        SettlementWriteResult conflict = repo.save(
                record("req-1", "vk-a", "2026-11", null,
                        UsageSource.NONE, BudgetSettlementStatus.UNKNOWN, "bv1"));

        assertThat(conflict).isEqualTo(SettlementWriteResult.IDEMPOTENCY_CONFLICT);
    }

    // ---------- sumForPeriod ----------

    @Test
    void should_sum_cost_in_period() {
        repo.save(record("r1", "vk-a", "2026-11", 100L,
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL, "bv1"));
        repo.save(record("r2", "vk-a", "2026-11", 250L,
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL, "bv1"));

        assertThat(repo.sumForPeriod("vk-a", "2026-11")).isEqualTo(350L);
    }

    @Test
    void should_exclude_null_cost_from_sum() {
        repo.save(record("r1", "vk-a", "2026-11", 100L,
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL, "bv1"));
        repo.save(record("r2", "vk-a", "2026-11", null,
                UsageSource.NONE, BudgetSettlementStatus.UNKNOWN, "bv1"));

        assertThat(repo.sumForPeriod("vk-a", "2026-11")).isEqualTo(100L);
    }

    @Test
    void should_exclude_other_periods_from_sum() {
        repo.save(record("r1", "vk-a", "2026-11", 100L,
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL, "bv1"));
        repo.save(record("r2", "vk-a", "2026-12", 999L,
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL, "bv1"));

        assertThat(repo.sumForPeriod("vk-a", "2026-11")).isEqualTo(100L);
    }

    @Test
    void should_exclude_other_keys_from_sum() {
        repo.save(record("r1", "vk-a", "2026-11", 100L,
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL, "bv1"));
        repo.save(record("r2", "vk-b", "2026-11", 999L,
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL, "bv1"));

        assertThat(repo.sumForPeriod("vk-a", "2026-11")).isEqualTo(100L);
    }

    @Test
    void should_return_zero_when_no_rows() {
        assertThat(repo.sumForPeriod("vk-empty", "2026-11")).isZero();
    }

    // ---------- count helpers ----------

    @Test
    void should_count_by_settlement_status() {
        repo.save(record("r1", "vk-a", "2026-11", 100L,
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL, "bv1"));
        repo.save(record("r2", "vk-a", "2026-11", 50L,
                UsageSource.PROVIDER, BudgetSettlementStatus.PARTIAL, "bv1"));
        repo.save(record("r3", "vk-a", "2026-11", null,
                UsageSource.NONE, BudgetSettlementStatus.UNKNOWN, "bv1"));

        assertThat(repo.countByStatusForPeriod("vk-a", "2026-11", BudgetSettlementStatus.FINAL))
                .isEqualTo(1);
        assertThat(repo.countByStatusForPeriod("vk-a", "2026-11", BudgetSettlementStatus.PARTIAL))
                .isEqualTo(1);
        assertThat(repo.countByStatusForPeriod("vk-a", "2026-11", BudgetSettlementStatus.UNKNOWN))
                .isEqualTo(1);
    }

    @Test
    void should_count_unpriced_only_for_known_usage() {
        // FINAL without pricing: unpriced.
        repo.save(record("r1", "vk-a", "2026-11", null,
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL, "bv1"));
        // PARTIAL without pricing: unpriced (ADR-005 decision 9 says the
        // counters overlap and PARTIAL can also be unpriced).
        repo.save(record("r2", "vk-a", "2026-11", null,
                UsageSource.PROVIDER, BudgetSettlementStatus.PARTIAL, "bv1"));
        // UNKNOWN: usage unknown, not "unpriced". Must not be counted here.
        repo.save(record("r3", "vk-a", "2026-11", null,
                UsageSource.NONE, BudgetSettlementStatus.UNKNOWN, "bv1"));
        // Priced: not unpriced.
        repo.save(record("r4", "vk-a", "2026-11", 100L,
                UsageSource.PROVIDER, BudgetSettlementStatus.FINAL, "bv1"));

        assertThat(repo.countUnpricedForPeriod("vk-a", "2026-11")).isEqualTo(2L);
    }

    // ---------- find ----------

    @Test
    void should_return_empty_for_unknown_request_id() {
        Optional<BudgetSettlementRecord> result = repo.findByRequestId("nope");
        assertThat(result).isEmpty();
    }

    @Test
    void should_roundtrip_all_fields() {
        Instant created = Instant.parse("2026-11-15T10:00:00Z");
        BudgetSettlementRecord r = new BudgetSettlementRecord(
                "req-1", "vk-a", "2026-11", 123L,
                "pv1", UsageSource.PROVIDER, BudgetSettlementStatus.FINAL,
                "bv1", created);

        repo.save(r);

        BudgetSettlementRecord got = repo.findByRequestId("req-1").orElseThrow();
        assertThat(got.requestId()).isEqualTo("req-1");
        assertThat(got.virtualKeyId()).isEqualTo("vk-a");
        assertThat(got.period()).isEqualTo("2026-11");
        assertThat(got.costMicrocents()).isEqualTo(123L);
        assertThat(got.pricingVersion()).isEqualTo("pv1");
        assertThat(got.usageSource()).isEqualTo(UsageSource.PROVIDER);
        assertThat(got.settlementStatus()).isEqualTo(BudgetSettlementStatus.FINAL);
        assertThat(got.budgetVersion()).isEqualTo("bv1");
        assertThat(got.createdAt()).isEqualTo(created);
    }

    private BudgetSettlementRecord record(String requestId, String vkId, String period,
                                          Long cost, UsageSource source,
                                          BudgetSettlementStatus status, String budgetVersion) {
        return new BudgetSettlementRecord(
                requestId, vkId, period, cost,
                cost == null ? null : "pv1",
                source, status, budgetVersion,
                Instant.parse("2026-11-15T10:00:00Z"));
    }
}