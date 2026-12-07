package com.mixinfer.api;

import com.mixinfer.auth.VirtualKey;
import com.mixinfer.auth.VirtualKeyRegistry;
import com.mixinfer.metering.budget.BudgetCache;
import com.mixinfer.metering.budget.BudgetKeyStateRegistry;
import com.mixinfer.metering.budget.BudgetLedger;
import com.mixinfer.metering.budget.BudgetRepository;
import com.mixinfer.metering.budget.BudgetSettlementStatus;
import com.mixinfer.metering.budget.BudgetStatusResponse;
import com.mixinfer.metering.budget.BudgetSummaryResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-only admin endpoints for the budget ledger (ADR-005 decision 12).
 *
 * <p>Authentication is enforced by {@code AdminKeyFilter}. A client
 * virtual key cannot reach these endpoints.
 *
 * <p><b>Period scope.</b> V0.4.1 only supports the current UTC month.
 * Omitting {@code period} uses it; supplying the current month explicitly
 * is accepted; any other month returns 400 {@code unsupported_period}.
 * Historical months are not derivable from cache (which loads only the
 * current month at startup) and their budget configuration is not
 * persisted, so returning a snapshot would be misleading.
 *
 * <p><b>Amount source.</b> Amounts come from
 * {@link BudgetLedger#snapshot(String, String)}, which reads all three
 * layers under one bucket lock. The database SUM is <em>not</em> read on
 * this path: since P1-1 the ledger is the authoritative in-memory view
 * after startup, and mixing DB SUM with cached pending would expose a
 * brief double-count window when a retry succeeds between the two reads.
 */
@RestController
@RequestMapping("/admin/budget")
public class AdminBudgetController {

    private final VirtualKeyRegistry virtualKeyRegistry;
    private final BudgetCache cache;
    private final BudgetKeyStateRegistry keyStateRegistry;
    private final BudgetLedger ledger;
    private final BudgetRepository repository;

    public AdminBudgetController(VirtualKeyRegistry virtualKeyRegistry,
                                 BudgetCache cache,
                                 BudgetKeyStateRegistry keyStateRegistry,
                                 BudgetLedger ledger,
                                 BudgetRepository repository) {
        this.virtualKeyRegistry = virtualKeyRegistry;
        this.cache = cache;
        this.keyStateRegistry = keyStateRegistry;
        this.ledger = ledger;
        this.repository = repository;
    }

    // ---------- period validation ----------

    /**
     * 400 with a machine-readable code so clients can distinguish
     * "bad syntax" ({@code invalid_period}) from
     * "valid but unsupported month" ({@code unsupported_period}).
     */
    static class PeriodValidationException extends RuntimeException {
        private final String code;

        PeriodValidationException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String getCode() {
            return code;
        }
    }

    @ExceptionHandler(PeriodValidationException.class)
    ResponseEntity<Map<String, Object>> handlePeriodValidation(
            PeriodValidationException e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", e.getCode());
        body.put("message", e.getMessage());
        return ResponseEntity.badRequest().body(body);
    }

    // ---------- endpoints ----------

    @GetMapping("/status")
    public BudgetStatusResponse status(
            @RequestParam String virtualKeyId,
            @RequestParam(required = false) String period) {

        YearMonth ym = parsePeriod(period);
        requireCurrentPeriod(ym);
        String periodStr = ym.toString();

        VirtualKey vk = virtualKeyRegistry.findById(virtualKeyId).orElseThrow(
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "Unknown virtual key: " + virtualKeyId));
        if (vk.getBudget() == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "No budget configured for virtual key: " + virtualKeyId);
        }

        long budget = vk.getBudget().microcentsPerMonth();
        BudgetLedger.BudgetSnapshot snap = ledger.snapshot(virtualKeyId, periodStr);
        long remaining = Math.max(0L, budget - snap.effectiveSpent());

        long pendingCount = ledger.countPendingFor(virtualKeyId);
        long unrecoverableCount = ledger.countUnrecoverableFor(virtualKeyId);

        long unpriced = repository.countUnpricedForPeriod(virtualKeyId, periodStr);
        long unknownUsage = repository.countByStatusForPeriod(
                virtualKeyId, periodStr, BudgetSettlementStatus.UNKNOWN);
        long partialUsage = repository.countByStatusForPeriod(
                virtualKeyId, periodStr, BudgetSettlementStatus.PARTIAL);

        return new BudgetStatusResponse(
                virtualKeyId,
                periodStr,
                budget,
                snap.persistedAmount(),
                snap.pendingAmount(),
                snap.unrecoverablePendingAmount(),
                snap.effectiveSpent(),
                remaining,
                ledger.getState().name(),
                keyStateRegistry.stateOf(virtualKeyId).name(),
                pendingCount,
                unrecoverableCount,
                unpriced,
                unknownUsage,
                partialUsage);
    }

    @GetMapping("/summary")
    public BudgetSummaryResponse summary(
            @RequestParam(required = false) String period) {

        YearMonth ym = parsePeriod(period);
        requireCurrentPeriod(ym);
        String periodStr = ym.toString();

        List<BudgetSummaryResponse.Row> rows = virtualKeyRegistry.budgetedKeys()
                .stream()
                .map(vk -> buildRow(vk, periodStr))
                .toList();

        return new BudgetSummaryResponse(
                periodStr,
                ledger.getState().name(),
                ledger.getIdempotencyConflictCount(),
                rows);
    }

    // ---------- helpers ----------

    private BudgetSummaryResponse.Row buildRow(VirtualKey vk, String period) {
        long budget = vk.getBudget().microcentsPerMonth();
        BudgetLedger.BudgetSnapshot snap = ledger.snapshot(vk.getId(), period);
        long remaining = Math.max(0L, budget - snap.effectiveSpent());

        return new BudgetSummaryResponse.Row(
                vk.getId(),
                budget,
                snap.persistedAmount(),
                snap.pendingAmount(),
                snap.unrecoverablePendingAmount(),
                snap.effectiveSpent(),
                remaining,
                keyStateRegistry.stateOf(vk.getId()).name(),
                ledger.countPendingFor(vk.getId()),
                ledger.countUnrecoverableFor(vk.getId()));
    }

    private YearMonth parsePeriod(String period) {
        if (period == null || period.isBlank()) {
            return YearMonth.now(ZoneOffset.UTC);
        }
        try {
            return YearMonth.parse(period);
        } catch (DateTimeParseException e) {
            throw new PeriodValidationException("invalid_period",
                    "invalid_period: must be yyyy-MM, got '" + period + "'");
        }
    }

    private void requireCurrentPeriod(YearMonth ym) {
        YearMonth current = YearMonth.now(ZoneOffset.UTC);
        if (!ym.equals(current)) {
            throw new PeriodValidationException("unsupported_period",
                    "unsupported_period: only the current UTC month ("
                            + current + ") can be queried in V0.4.1; got " + ym);
        }
    }
}