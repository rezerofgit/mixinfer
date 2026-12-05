package com.mixinfer.api;

import com.mixinfer.auth.VirtualKey;
import com.mixinfer.auth.VirtualKeyRegistry;
import com.mixinfer.metering.budget.BudgetCache;
import com.mixinfer.metering.budget.BudgetKeyState;
import com.mixinfer.metering.budget.BudgetKeyStateRegistry;
import com.mixinfer.metering.budget.BudgetLedger;
import com.mixinfer.metering.budget.BudgetRepository;
import com.mixinfer.metering.budget.BudgetSettlementStatus;
import com.mixinfer.metering.budget.BudgetStatusResponse;
import com.mixinfer.metering.budget.BudgetSummaryResponse;
import com.mixinfer.metering.budget.PeriodBucket;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.List;

/**
 * Read-only admin endpoints for the budget ledger (ADR-005 decision 12).
 *
 * <p>Authentication is enforced by {@code AdminKeyFilter}: a valid admin
 * bearer token is required for every {@code /admin/**} request, and a
 * client virtual key cannot reach these endpoints.
 *
 * <p>{@code period} must parse as a valid {@link YearMonth} (format
 * {@code yyyy-MM}). "2026-1", "2026-13", "2026-AB", "2026-11-01" all
 * return 400. When omitted, the current UTC month is used.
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

    @GetMapping("/status")
    public BudgetStatusResponse status(
            @RequestParam String virtualKeyId,
            @RequestParam(required = false) String period) {

        YearMonth ym = parsePeriod(period);
        String periodStr = ym.toString();

        VirtualKey vk = virtualKeyRegistry.findById(virtualKeyId).orElseThrow(
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "Unknown virtual key: " + virtualKeyId));
        if (vk.getBudget() == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "No budget configured for virtual key: " + virtualKeyId);
        }

        long budget = vk.getBudget().microcentsPerMonth();
        PeriodBucket bucket = cache.bucketFor(virtualKeyId, periodStr);

        long persisted = repository.sumForPeriod(virtualKeyId, periodStr);
        long pending = bucket.pendingAmount();
        long unrecoverable = bucket.unrecoverablePendingAmount();
        long effective = persisted + pending + unrecoverable;
        long remaining = Math.max(0L, budget - effective);

        BudgetLedger global = ledger;
        long pendingCount = global.countPendingFor(virtualKeyId);
        long unrecoverableCount = global.countUnrecoverableFor(virtualKeyId);

        long unpriced = repository.countUnpricedForPeriod(virtualKeyId, periodStr);
        long unknownUsage = repository.countByStatusForPeriod(
                virtualKeyId, periodStr, BudgetSettlementStatus.UNKNOWN);
        long partialUsage = repository.countByStatusForPeriod(
                virtualKeyId, periodStr, BudgetSettlementStatus.PARTIAL);

        return new BudgetStatusResponse(
                virtualKeyId,
                periodStr,
                budget,
                persisted,
                pending,
                unrecoverable,
                effective,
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

    private BudgetSummaryResponse.Row buildRow(VirtualKey vk, String period) {
        long budget = vk.getBudget().microcentsPerMonth();
        PeriodBucket bucket = cache.bucketFor(vk.getId(), period);

        long persisted = repository.sumForPeriod(vk.getId(), period);
        long pending = bucket.pendingAmount();
        long unrecoverable = bucket.unrecoverablePendingAmount();
        long effective = persisted + pending + unrecoverable;
        long remaining = Math.max(0L, budget - effective);

        return new BudgetSummaryResponse.Row(
                vk.getId(),
                budget,
                persisted,
                pending,
                unrecoverable,
                effective,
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
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Invalid period: must be yyyy-MM, got '" + period + "'");
        }
    }
}