package com.mixinfer.metering.budget;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.format.DateTimeParseException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BudgetPeriodTest {

    @Test
    void should_derive_period_from_utc_wall_clock() {
        assertThat(BudgetPeriod.of(Instant.parse("2026-11-15T12:00:00Z")))
                .isEqualTo("2026-11");
    }

    @Test
    void should_use_utc_not_local_time_at_month_boundary() {
        // 2026-11-30 23:59:59 UTC is still November in UTC even if the
        // server's local zone has already rolled over.
        assertThat(BudgetPeriod.of(Instant.parse("2026-11-30T23:59:59Z")))
                .isEqualTo("2026-11");
        // 2026-12-01 00:00:00 UTC starts December.
        assertThat(BudgetPeriod.of(Instant.parse("2026-12-01T00:00:00Z")))
                .isEqualTo("2026-12");
    }

    @Test
    void should_handle_year_boundary() {
        assertThat(BudgetPeriod.of(Instant.parse("2026-12-31T23:59:59Z")))
                .isEqualTo("2026-12");
        assertThat(BudgetPeriod.of(Instant.parse("2027-01-01T00:00:00Z")))
                .isEqualTo("2027-01");
    }

    @Test
    void should_handle_leap_year_february() {
        assertThat(BudgetPeriod.of(Instant.parse("2024-02-29T12:00:00Z")))
                .isEqualTo("2024-02");
    }

    @Test
    void should_compute_start_of_period() {
        assertThat(BudgetPeriod.startOf("2026-11"))
                .isEqualTo(Instant.parse("2026-11-01T00:00:00Z"));
    }

    @Test
    void should_compute_start_of_next_month() {
        assertThat(BudgetPeriod.startOfNextMonth("2026-11"))
                .isEqualTo(Instant.parse("2026-12-01T00:00:00Z"));
    }

    @Test
    void should_roll_over_year_for_december() {
        assertThat(BudgetPeriod.startOfNextMonth("2026-12"))
                .isEqualTo(Instant.parse("2027-01-01T00:00:00Z"));
    }

    @Test
    void should_reject_single_digit_month() {
        assertThatThrownBy(() -> BudgetPeriod.startOf("2026-1"))
                .isInstanceOf(DateTimeParseException.class);
    }

    @Test
    void should_reject_out_of_range_month() {
        assertThatThrownBy(() -> BudgetPeriod.startOf("2026-13"))
                .isInstanceOf(DateTimeParseException.class);
    }

    @Test
    void should_reject_non_numeric_month() {
        assertThatThrownBy(() -> BudgetPeriod.startOf("2026-AB"))
                .isInstanceOf(DateTimeParseException.class);
    }

    @Test
    void should_reject_full_date_input() {
        assertThatThrownBy(() -> BudgetPeriod.startOf("2026-11-01"))
                .isInstanceOf(DateTimeParseException.class);
    }
}