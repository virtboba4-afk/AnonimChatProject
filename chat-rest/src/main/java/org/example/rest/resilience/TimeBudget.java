package org.example.rest.resilience;

import java.time.Duration;
import java.util.function.LongSupplier;

/** Локальный бюджет времени на монотонных часах. По сети не передаётся. */
final class TimeBudget {

    private final LongSupplier nanoClock;
    private final long startedAt;
    private final Duration allowance;

    TimeBudget(LongSupplier nanoClock, Duration allowance) {
        this.nanoClock = nanoClock;
        this.startedAt = nanoClock.getAsLong();
        this.allowance = allowance;
    }

    Duration remaining() {
        Duration left = allowance.minusNanos(nanoClock.getAsLong() - startedAt);
        return left.isNegative() ? Duration.ZERO : left;
    }

    boolean allows(Duration required) {
        return remaining().compareTo(required) >= 0;
    }
}
