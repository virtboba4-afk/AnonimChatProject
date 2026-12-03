package org.example.rest.client;

public enum DegradationReason {
    CIRCUIT_OPEN,
    CAPACITY_LIMIT,
    RATE_LIMIT,
    DEPENDENCY_TIMEOUT,
    DEPENDENCY_UNAVAILABLE,
    BUDGET_EXHAUSTED
}
