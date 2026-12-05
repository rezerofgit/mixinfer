package com.mixinfer.exception;

import com.mixinfer.openai.OpenAIErrorResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class GlobalExceptionHandlerBudgetTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void budget_exceeded_maps_to_429_with_retry_after() {
        BudgetExceededException e = new BudgetExceededException(
                "Monthly budget exceeded for virtual key",
                Duration.ofSeconds(3600),
                1_000_000_000L,
                1_500_000_000L);

        ResponseEntity<OpenAIErrorResponse> response = handler.handleBudgetExceeded(e);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("3600");
        assertThat(response.getBody().getError().getCode()).isEqualTo("budget_exceeded");
    }

    @Test
    void budget_exceeded_rounds_retry_after_up() {
        BudgetExceededException e = new BudgetExceededException(
                "msg", Duration.ofMillis(1500), 100L, 200L);

        ResponseEntity<OpenAIErrorResponse> response = handler.handleBudgetExceeded(e);

        // 1500ms -> ceil -> 2s
        assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("2");
    }

    @Test
    void budget_exceeded_floors_retry_after_at_1s() {
        BudgetExceededException e = new BudgetExceededException(
                "msg", Duration.ZERO, 100L, 200L);

        ResponseEntity<OpenAIErrorResponse> response = handler.handleBudgetExceeded(e);

        assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("1");
    }

    @Test
    void admission_unavailable_maps_to_503() {
        AdmissionUnavailableException e =
                new AdmissionUnavailableException("budget ledger unavailable");

        ResponseEntity<OpenAIErrorResponse> response =
                handler.handleAdmissionUnavailable(e);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody().getError().getCode())
                .isEqualTo("admission_unavailable");
    }
}