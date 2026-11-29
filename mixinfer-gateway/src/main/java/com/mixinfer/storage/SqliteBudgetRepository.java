package com.mixinfer.storage;

import com.mixinfer.domain.UsageSource;
import com.mixinfer.metering.budget.BudgetRepository;
import com.mixinfer.metering.budget.BudgetSettlementRecord;
import com.mixinfer.metering.budget.BudgetSettlementStatus;
import com.mixinfer.metering.budget.SettlementWriteResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * SQLite-backed {@link BudgetRepository} (ADR-005 decisions 1 and 2).
 *
 * <p>Implements idempotent write via {@code INSERT ... ON CONFLICT DO NOTHING}
 * followed by a field-by-field comparison of the existing row. Never overwrites.
 * Persistence failures are surfaced as {@link SettlementWriteResult#PERSISTENCE_FAILED}
 * rather than thrown, so the ledger can keep the client response intact.
 */
@Repository
public class SqliteBudgetRepository implements BudgetRepository {

    private static final Logger log = LoggerFactory.getLogger(SqliteBudgetRepository.class);

    private final JdbcTemplate jdbc;

    public SqliteBudgetRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public SettlementWriteResult save(BudgetSettlementRecord r) {
        try {
            int inserted = jdbc.update("""
                    INSERT INTO budget_settlements (
                        request_id, virtual_key_id, period, cost_microcents,
                        pricing_version, usage_source, settlement_status,
                        budget_version, created_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(request_id) DO NOTHING
                    """,
                    r.requestId(),
                    r.virtualKeyId(),
                    r.period(),
                    r.costMicrocents(),
                    r.pricingVersion(),
                    r.usageSource() == null ? null : r.usageSource().name(),
                    r.settlementStatus() == null ? null : r.settlementStatus().name(),
                    r.budgetVersion(),
                    r.createdAt() == null ? null : r.createdAt().toEpochMilli());

            if (inserted > 0) {
                return SettlementWriteResult.INSERTED;
            }
            return compareExisting(r);

        } catch (DataAccessException e) {
            // Includes constraint violations from our own CHECK clauses if a
            // caller bypassed validation. Those are bugs, but surfacing them
            // as PERSISTENCE_FAILED keeps the request path unaffected.
            log.warn("Budget settlement save failed requestId={}: {}",
                    r.requestId(), e.getMessage());
            return SettlementWriteResult.PERSISTENCE_FAILED;
        }
    }

    private SettlementWriteResult compareExisting(BudgetSettlementRecord r) {
        Optional<BudgetSettlementRecord> existing = findByRequestId(r.requestId());
        if (existing.isEmpty()) {
            // A concurrent delete between the ON CONFLICT and this read is not
            // a state the ledger can make sense of. Treat as conflict.
            log.warn("Budget settlement row missing after conflict requestId={}",
                    r.requestId());
            return SettlementWriteResult.IDEMPOTENCY_CONFLICT;
        }

        BudgetSettlementRecord e = existing.get();
        boolean identical =
                Objects.equals(e.virtualKeyId(), r.virtualKeyId())
                        && Objects.equals(e.period(), r.period())
                        && Objects.equals(e.costMicrocents(), r.costMicrocents())
                        && Objects.equals(e.pricingVersion(), r.pricingVersion())
                        && e.usageSource() == r.usageSource()
                        && e.settlementStatus() == r.settlementStatus()
                        && Objects.equals(e.budgetVersion(), r.budgetVersion());

        return identical
                ? SettlementWriteResult.DUPLICATE_IDENTICAL
                : SettlementWriteResult.IDEMPOTENCY_CONFLICT;
    }

    @Override
    public Optional<BudgetSettlementRecord> findByRequestId(String requestId) {
        List<BudgetSettlementRecord> rows = jdbc.query(
                "SELECT * FROM budget_settlements WHERE request_id = ?",
                (rs, n) -> mapRow(rs),
                requestId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public long sumForPeriod(String virtualKeyId, String period) {
        Long sum = jdbc.queryForObject("""
                SELECT COALESCE(SUM(cost_microcents), 0)
                  FROM budget_settlements
                 WHERE virtual_key_id = ?
                   AND period = ?
                   AND cost_microcents IS NOT NULL
                """, Long.class, virtualKeyId, period);
        return sum == null ? 0L : sum;
    }

    @Override
    public long countByStatusForPeriod(String virtualKeyId, String period,
                                       BudgetSettlementStatus status) {
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*)
                  FROM budget_settlements
                 WHERE virtual_key_id = ?
                   AND period = ?
                   AND settlement_status = ?
                """, Long.class, virtualKeyId, period, status.name());
        return count == null ? 0L : count;
    }

    @Override
    public long countUnpricedForPeriod(String virtualKeyId, String period) {
        // "Unpriced" means usage was known but no price was configured. Rows
        // whose usage is UNKNOWN are counted separately; they are not the same
        // condition (ADR-005 decision 9).
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*)
                  FROM budget_settlements
                 WHERE virtual_key_id = ?
                   AND period = ?
                   AND cost_microcents IS NULL
                   AND settlement_status IN ('FINAL', 'PARTIAL')
                """, Long.class, virtualKeyId, period);
        return count == null ? 0L : count;
    }

    private BudgetSettlementRecord mapRow(ResultSet rs) throws SQLException {
        Long cost = rs.getObject("cost_microcents") == null
                ? null : rs.getLong("cost_microcents");
        String usageSource = rs.getString("usage_source");
        String status = rs.getString("settlement_status");
        Long createdAt = rs.getObject("created_at") == null
                ? null : rs.getLong("created_at");

        return new BudgetSettlementRecord(
                rs.getString("request_id"),
                rs.getString("virtual_key_id"),
                rs.getString("period"),
                cost,
                rs.getString("pricing_version"),
                usageSource == null ? null : UsageSource.valueOf(usageSource),
                status == null ? null : BudgetSettlementStatus.valueOf(status),
                rs.getString("budget_version"),
                createdAt == null ? null
                        : java.time.Instant.ofEpochMilli(createdAt));
    }
}