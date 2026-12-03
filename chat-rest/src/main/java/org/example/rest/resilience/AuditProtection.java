package org.example.rest.resilience;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.example.rest.client.ActivityEntry;
import org.example.rest.client.ActivityResult;
import org.example.rest.client.DegradationReason;
import org.example.rest.config.ResilienceSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * Порядок: RateLimiter -> Bulkhead -> CircuitBreaker -> Retry -> HTTP.
 * Локальные отказы не портят статистику выключателя; слот и разрешение расходуются
 * один раз на операцию, включая повтор.
 */
@Component
public class AuditProtection {

    private static final Logger log = LoggerFactory.getLogger(AuditProtection.class);

    private final AuditRetry retry;
    private final MeterRegistry registry;
    private final CircuitBreaker breaker;
    private final Bulkhead bulkhead;
    private final RateLimiter limiter;

    public AuditProtection(AuditRetry retry, ResilienceSettings settings, MeterRegistry registry) {
        this.retry = retry;
        this.registry = registry;
        this.breaker = CircuitBreaker.of("audit", CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(settings.windowSize())
                .minimumNumberOfCalls(settings.minimumCalls())
                .failureRateThreshold(settings.failureThreshold())
                .waitDurationInOpenState(settings.openWait())
                .permittedNumberOfCallsInHalfOpenState(settings.halfOpenCalls())
                .automaticTransitionFromOpenToHalfOpenEnabled(false)
                .recordException(HttpFailures::isDependencyFailure)
                .ignoreException(error -> !HttpFailures.isDependencyFailure(error))
                .build());
        this.bulkhead = Bulkhead.of("audit", BulkheadConfig.custom()
                .maxConcurrentCalls(settings.maxConcurrentCalls())
                .maxWaitDuration(Duration.ZERO)
                .build());
        this.limiter = RateLimiter.of("audit", RateLimiterConfig.custom()
                .limitForPeriod(settings.limitForPeriod())
                .limitRefreshPeriod(settings.limitRefreshPeriod())
                .timeoutDuration(Duration.ZERO)
                .build());

        for (CircuitBreaker.State state : List.of(CircuitBreaker.State.CLOSED, CircuitBreaker.State.OPEN,
                CircuitBreaker.State.HALF_OPEN)) {
            Gauge.builder("chat.activity.breaker.state", breaker, b -> b.getState() == state ? 1 : 0)
                    .tag("state", tag(state)).register(registry);
        }
        Gauge.builder("chat.activity.bulkhead.available", bulkhead,
                b -> b.getMetrics().getAvailableConcurrentCalls()).register(registry);
        registry.counter("chat.activity.results", "outcome", "success");
        for (DegradationReason reason : DegradationReason.values()) {
            registry.counter("chat.activity.results", "outcome", reason.name());
        }
        breaker.getEventPublisher().onStateTransition(event -> transition(
                event.getStateTransition().getFromState(), event.getStateTransition().getToState()));
    }

    public ActivityResult execute(Supplier<List<ActivityEntry>> request) {
        try {
            List<ActivityEntry> entries = limiter.executeSupplier(() ->
                    bulkhead.executeSupplier(() ->
                            breaker.executeSupplier(() -> retry.execute(request))));
            registry.counter("chat.activity.results", "outcome", "success").increment();
            return ActivityResult.full(entries);
        } catch (RuntimeException failure) {
            DegradationReason reason = reasonOf(failure);
            if (reason == null) {
                // 401/403/404, ошибка формата или баг: не маскируем
                throw failure;
            }
            registry.counter("chat.activity.results", "outcome", reason.name()).increment();
            return ActivityResult.degraded(reason);
        }
    }

    private static DegradationReason reasonOf(RuntimeException failure) {
        if (failure instanceof CallNotPermittedException) {
            return DegradationReason.CIRCUIT_OPEN;
        }
        if (failure instanceof BulkheadFullException) {
            return DegradationReason.CAPACITY_LIMIT;
        }
        if (failure instanceof RequestNotPermitted) {
            return DegradationReason.RATE_LIMIT;
        }
        if (failure instanceof BudgetExhaustedException) {
            return DegradationReason.BUDGET_EXHAUSTED;
        }
        if (!HttpFailures.isDependencyFailure(failure)) {
            return null;
        }
        return HttpFailures.isTimeout(failure)
                ? DegradationReason.DEPENDENCY_TIMEOUT : DegradationReason.DEPENDENCY_UNAVAILABLE;
    }

    private void transition(CircuitBreaker.State from, CircuitBreaker.State to) {
        registry.counter("chat.activity.breaker.transitions", "from", tag(from), "to", tag(to)).increment();
        try (MDC.MDCCloseable event = MDC.putCloseable("event", "activity.breaker.transition");
             MDC.MDCCloseable source = MDC.putCloseable("from", tag(from));
             MDC.MDCCloseable target = MDC.putCloseable("to", tag(to))) {
            log.warn("Circuit breaker {} -> {}", tag(from), tag(to));
        }
    }

    private static String tag(CircuitBreaker.State state) {
        return state.name().toLowerCase(Locale.ROOT);
    }

    CircuitBreaker breaker() {
        return breaker;
    }

    Bulkhead bulkhead() {
        return bulkhead;
    }
}
