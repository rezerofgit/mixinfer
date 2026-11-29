package com.mixinfer.metering.budget;

import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;

/**
 * UTC month arithmetic for budget periods (ADR-005 decision 6).
 *
 * <p>Periods are expressed as ISO year-month strings (for example "2026-11")
 * derived from the UTC wall clock. A request's period is fixed at admission
 * time from {@link com.mixinfer.metering.budget.BudgetTicket#period()}, never
 * recomputed at settlement.
 *
 * <p>{@link YearMonth#parse(CharSequence)} enforces exactly two digits for the
 * month, so "2026-1" is rejected — this matches the Admin API validation
 * required by ADR-005 decision 12.
 */
public final class BudgetPeriod {

    private BudgetPeriod() {
    }

    /** Returns the UTC month of {@code instant} in "YYYY-MM" form. */
    public static String of(Instant instant) {
        return YearMonth.from(instant.atZone(ZoneOffset.UTC)).toString();
    }

    /** Returns the current UTC month in "YYYY-MM" form. */
    public static String current() {
        return of(Instant.now());
    }

    /**
     * Returns the first instant of {@code period} in UTC.
     *
     * @throws java.time.format.DateTimeParseException if {@code period} is not
     *         a valid "YYYY-MM" string
     */
    public static Instant startOf(String period) {
        return YearMonth.parse(period)
                .atDay(1)
                .atStartOfDay(ZoneOffset.UTC)
                .toInstant();
    }

    /**
     * Returns the first instant of the month following {@code period} in UTC.
     * This is the reset point used to compute {@code Retry-After}
     * (ADR-005 decision 10).
     */
    public static Instant startOfNextMonth(String period) {
        return YearMonth.parse(period)
                .plusMonths(1)
                .atDay(1)
                .atStartOfDay(ZoneOffset.UTC)
                .toInstant();
    }
}