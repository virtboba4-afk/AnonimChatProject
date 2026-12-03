package org.example.rest.resilience;

import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.example.rest.config.AuditSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Единственное место, где повторяется чтение активности: максимум одна повторная попытка.
 * Состояние попыток создаётся на каждый вызов, общими остаются только счётчики.
 */
@Component
public class AuditRetry {

    private static final Logger log = LoggerFactory.getLogger(AuditRetry.class);

    private final AuditSettings settings;
    private final LongSupplier nanoClock;
    private final RetryDelay delay;
    private final Counter operationSuccess;
    private final Counter operationFailure;
    private final Counter operationBudget;
    private final Counter attemptSuccess;
    private final Counter attemptFailure;
    private final Counter retries;

    @Autowired
    public AuditRetry(AuditSettings settings, MeterRegistry registry) {
        this(settings, registry, System::nanoTime, Clock.systemUTC(),
                () -> ThreadLocalRandom.current().nextDouble());
    }

    AuditRetry(AuditSettings settings, MeterRegistry registry, LongSupplier nanoClock, Clock clock,
               DoubleSupplier random) {
        this.settings = settings;
        this.nanoClock = nanoClock;
        this.delay = new RetryDelay(settings, clock, random);
        this.operationSuccess = registry.counter("chat.activity.operations", "result", "success");
        this.operationFailure = registry.counter("chat.activity.operations", "result", "failure");
        this.operationBudget = registry.counter("chat.activity.operations", "result", "budget_exhausted");
        this.attemptSuccess = registry.counter("chat.activity.attempts", "result", "success");
        this.attemptFailure = registry.counter("chat.activity.attempts", "result", "failure");
        this.retries = registry.counter("chat.activity.retries");
    }

    public <T> T execute(Supplier<T> call) {
        Execution execution = new Execution(new TimeBudget(nanoClock, settings.budget()));
        Retry retry = Retry.of("audit", RetryConfig.custom()
                .maxAttempts(settings.maxAttempts())
                .intervalBiFunction((attempt, outcome) -> execution.nextDelay.toMillis())
                .retryOnException(execution::mayRetry)
                .build());
        try {
            T result = retry.executeSupplier(() -> execution.attempt(call));
            operationSuccess.increment();
            return result;
        } catch (RuntimeException failure) {
            if (execution.budgetExhausted) {
                operationBudget.increment();
                throw new BudgetExhaustedException(failure);
            }
            operationFailure.increment();
            throw failure;
        }
    }

    private final class Execution {

        private final TimeBudget budget;
        private int attempt;
        private Duration nextDelay = Duration.ZERO;
        private boolean budgetExhausted;

        private Execution(TimeBudget budget) {
            this.budget = budget;
        }

        private <T> T attempt(Supplier<T> call) {
            attempt++;
            event("activity.attempt", attempt, null);
            try {
                T result = call.get();
                attemptSuccess.increment();
                return result;
            } catch (RuntimeException failure) {
                attemptFailure.increment();
                throw failure;
            }
        }

        private boolean mayRetry(Throwable error) {
            // Resilience4j спрашивает предикат и после последней попытки
            if (attempt >= settings.maxAttempts() || !HttpFailures.isTransient(error)) {
                return false;
            }
            nextDelay = delay.afterFailure(attempt, error);
            if (!budget.allows(nextDelay.plus(settings.attemptAllowance()).plus(settings.reserve()))) {
                budgetExhausted = true;
                event("activity.budget_exhausted", attempt, nextDelay);
                return false;
            }
            retries.increment();
            event("activity.retry", attempt + 1, nextDelay);
            return true;
        }
    }

    private static void event(String name, int attempt, Duration delay) {
        try (MDC.MDCCloseable event = MDC.putCloseable("event", name);
             MDC.MDCCloseable number = MDC.putCloseable("attempt", String.valueOf(attempt));
             MDC.MDCCloseable wait = delay == null ? null
                     : MDC.putCloseable("delayMs", String.valueOf(delay.toMillis()))) {
            log.info("{} attempt={}", name, attempt);
        }
    }
}
