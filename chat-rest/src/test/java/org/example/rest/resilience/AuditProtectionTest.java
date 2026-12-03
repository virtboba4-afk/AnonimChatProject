package org.example.rest.resilience;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.example.rest.client.ActivityEntry;
import org.example.rest.client.ActivityResult;
import org.example.rest.client.DegradationReason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.HttpClientErrorException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuditProtectionTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final AtomicInteger calls = new AtomicInteger();

    private AuditProtection protection(int concurrent, int limit) {
        return new AuditProtection(new AuditRetry(Fixtures.audit(Duration.ZERO), registry),
                Fixtures.resilience(concurrent, limit), registry);
    }

    private Supplier<List<ActivityEntry>> failing(RuntimeException error) {
        return () -> {
            calls.incrementAndGet();
            throw error;
        };
    }

    @Test
    void fiveLogicalFailuresMakeTenAttemptsThenCircuitStopsCalls() {
        AuditProtection protection = protection(4, 100);
        for (int i = 0; i < 5; i++) {
            assertThat(protection.execute(failing(Fixtures.status(503, null))).reason())
                    .isEqualTo(DegradationReason.DEPENDENCY_UNAVAILABLE);
        }
        assertThat(calls).hasValue(10);
        assertThat(protection.breaker().getState()).isEqualTo(CircuitBreaker.State.OPEN);

        ActivityResult rejected = protection.execute(failing(Fixtures.timeout()));
        assertThat(rejected).isEqualTo(ActivityResult.degraded(DegradationReason.CIRCUIT_OPEN));
        assertThat(calls).hasValue(10);
        assertThat(registry.get("chat.activity.breaker.state").tag("state", "open").gauge().value()).isEqualTo(1);
    }

    @Test
    void twoSuccessfulProbesCloseCircuit() {
        AuditProtection protection = protection(4, 100);
        protection.breaker().transitionToOpenState();
        protection.breaker().transitionToHalfOpenState();
        assertThat(protection.execute(List::of).degraded()).isFalse();
        assertThat(protection.breaker().getState()).isEqualTo(CircuitBreaker.State.HALF_OPEN);
        assertThat(protection.execute(List::of).degraded()).isFalse();
        assertThat(protection.breaker().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void failedProbesReopenCircuit() {
        AuditProtection protection = protection(4, 100);
        protection.breaker().transitionToOpenState();
        protection.breaker().transitionToHalfOpenState();
        protection.execute(failing(Fixtures.timeout()));
        protection.execute(failing(Fixtures.timeout()));
        assertThat(protection.breaker().getState()).isEqualTo(CircuitBreaker.State.OPEN);
    }

    @Test
    void timeoutsAndBudgetHaveOwnReasons() {
        AuditProtection protection = protection(4, 100);
        assertThat(protection.execute(failing(Fixtures.timeout())).reason())
                .isEqualTo(DegradationReason.DEPENDENCY_TIMEOUT);
        assertThat(protection.execute(failing(Fixtures.status(503, "30"))).reason())
                .isEqualTo(DegradationReason.BUDGET_EXHAUSTED);
    }

    /** Негативная проверка: защита не прячет ошибки доступа, данных и кода. */
    @ParameterizedTest
    @ValueSource(ints = {400, 401, 403, 404})
    void clientErrorsAreNeitherMaskedNorCounted(int status) {
        AuditProtection protection = protection(4, 100);
        for (int i = 0; i < 6; i++) {
            assertThatThrownBy(() -> protection.execute(failing(Fixtures.status(status, null))))
                    .isInstanceOf(HttpClientErrorException.class);
        }
        assertThat(protection.breaker().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(protection.breaker().getMetrics().getNumberOfBufferedCalls()).isZero();
    }

    @Test
    void bugsAreNotMasked() {
        assertThatThrownBy(() -> protection(4, 100).execute(failing(new NullPointerException("bug"))))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void bulkheadRejectsThirdCallAndReleasesSlots() throws Exception {
        AuditProtection protection = protection(2, 100);
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<ActivityResult>> running = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                running.add(pool.submit(() -> protection.execute(() -> {
                    entered.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                    return List.of();
                })));
            }
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            assertThat(protection.execute(List::of).reason()).isEqualTo(DegradationReason.CAPACITY_LIMIT);
            assertThat(protection.breaker().getMetrics().getNumberOfBufferedCalls()).isZero();

            release.countDown();
            for (Future<ActivityResult> result : running) {
                assertThat(result.get(5, TimeUnit.SECONDS).degraded()).isFalse();
            }
            assertThat(protection.bulkhead().getMetrics().getAvailableConcurrentCalls()).isEqualTo(2);
            assertThat(protection.breaker().getMetrics().getNumberOfFailedCalls()).isZero();
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void retryUsesOneRateLimiterPermission() {
        AuditProtection protection = protection(4, 2);
        assertThat(protection.execute(failing(Fixtures.timeout())).reason())
                .isEqualTo(DegradationReason.DEPENDENCY_TIMEOUT);
        assertThat(calls).hasValue(2);
        assertThat(protection.execute(List::of).degraded()).isFalse();
        assertThat(protection.execute(List::of).reason()).isEqualTo(DegradationReason.RATE_LIMIT);
    }
}
