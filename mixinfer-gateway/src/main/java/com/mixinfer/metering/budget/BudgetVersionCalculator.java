package com.mixinfer.metering.budget;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Computes the budget configuration fingerprint carried on
 * {@link BudgetTicket#budgetVersion()} (ADR-005 decision 6).
 *
 * <p>The fingerprint covers virtual key id, monthly limit, currency, and
 * strategy version. It deliberately excludes authentication secrets. Full
 * SHA-256 (64 hex chars) is kept; truncation would not save anything
 * measurable and would weaken collision resistance.
 *
 * <p>Callers must ensure {@code virtualKeyId} does not contain '|' or
 * newline; this is validated at startup in {@code VirtualKeyRegistry}.
 */
public final class BudgetVersionCalculator {

    private static final String CURRENCY = "USD";
    private static final String STRATEGY = "monthly-budget-v1";

    private BudgetVersionCalculator() {
    }

    public static String of(String virtualKeyId, long microcentsPerMonth) {
        String canonical = virtualKeyId + "|" + microcentsPerMonth
                + "|" + CURRENCY + "|" + STRATEGY;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}