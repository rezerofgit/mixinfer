package com.mixinfer.metering.budget;

import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks {@link BudgetKeyState} per virtual key (ADR-005 decision 4).
 *
 * <p>Quarantine is deliberately not persisted and not auto-recovered: the
 * ADR requires manual diagnosis, root-cause fix, and a process restart.
 * A key not present in the map is {@link BudgetKeyState#ACTIVE}.
 *
 * <p>{@link #quarantine(String)} is idempotent and safe to call from
 * multiple threads.
 */
@Component
public class BudgetKeyStateRegistry {

    private final ConcurrentHashMap<String, BudgetKeyState> states =
            new ConcurrentHashMap<>();

    /** Returns the state for {@code virtualKeyId}; ACTIVE if none recorded. */
    public BudgetKeyState stateOf(String virtualKeyId) {
        return states.getOrDefault(virtualKeyId, BudgetKeyState.ACTIVE);
    }

    /** Transitions the key to QUARANTINED. Idempotent. */
    public void quarantine(String virtualKeyId) {
        states.put(virtualKeyId, BudgetKeyState.QUARANTINED);
    }
}