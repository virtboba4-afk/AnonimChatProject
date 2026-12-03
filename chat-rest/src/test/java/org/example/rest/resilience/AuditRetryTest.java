package org.example.rest.resilience;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.ResourceAccessException;

import javax.net.ssl.SSLHandshakeException;
import java.io.EOFException;
import java.net.ConnectException;
import java.nio.channels.UnresolvedAddressException;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuditRetryTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-22T12:00:00Z"), ZoneOffset.UTC);

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final AtomicLong nanos = new AtomicLong();
    private final AtomicInteger calls = new AtomicInteger();
    private final AuditRetry retry = new AuditRetry(
            Fixtures.audit(Duration.ZERO), registry, nanos::get, CLOCK, () -> 0.5);

    private Supplier<String> failing(RuntimeException error) {
        return () -> {
            calls.incrementAndGet();
            throw error;
        };
    }

    @Test
    void transientFailureThenSuccessMakesTwoAttempts() {
        String result = retry.execute(() -> {
            if (calls.incrementAndGet() == 1) {
                throw Fixtures.timeout();
            }
            return "ok";
        });
        assertThat(result).isEqualTo("ok");
        assertThat(calls).hasValue(2);
        assertThat(registry.counter("chat.activity.retries").count()).isEqualTo(1);
        assertThat(registry.counter("chat.activity.operations", "result", "success").count()).isEqualTo(1);
        assertThat(registry.counter("chat.activity.attempts", "result", "failure").count()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 502, 503, 504})
    void retryableStatusesStopAfterSecondAttempt(int status) {
        assertThatThrownBy(() -> retry.execute(failing(Fixtures.status(status, null))));
        assertThat(calls).hasValue(2);
        assertThat(registry.counter("chat.activity.operations", "result", "failure").count()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 401, 403, 404, 409, 422, 500})
    void otherStatusesAreNotRetried(int status) {
        assertThatThrownBy(() -> retry.execute(failing(Fixtures.status(status, null))));
        assertThat(calls).hasValue(1);
    }

    @Test
    void connectionFailuresAreTransientButTlsAndDnsAreNot() {
        assertThat(HttpFailures.isTransient(new ResourceAccessException("x", new ConnectException()))).isTrue();
        assertThat(HttpFailures.isTransient(new ResourceAccessException("x", new EOFException()))).isTrue();
        assertThat(HttpFailures.isTransient(new ResourceAccessException("x", new SSLHandshakeException("x")))).isFalse();
        assertThat(HttpFailures.isTransient(new ResourceAccessException("x", new UnknownHostException()))).isFalse();
        ConnectException unresolved = new ConnectException();
        unresolved.initCause(new UnresolvedAddressException());
        assertThat(HttpFailures.isTransient(new ResourceAccessException("x", unresolved))).isFalse();
        assertThat(HttpFailures.isTransient(new NullPointerException())).isFalse();
    }

    @Test
    void longRetryAfterExhaustsBudgetWithoutSleeping() {
        assertThatThrownBy(() -> retry.execute(failing(Fixtures.status(503, "30"))))
                .isInstanceOf(BudgetExhaustedException.class);
        assertThat(calls).hasValue(1);
        assertThat(registry.counter("chat.activity.operations", "result", "budget_exhausted").count()).isEqualTo(1);
    }

    @Test
    void spentBudgetForbidsSecondAttempt() {
        Supplier<String> slow = () -> {
            calls.incrementAndGet();
            nanos.addAndGet(Duration.ofMillis(1600).toNanos());
            throw Fixtures.timeout();
        };
        assertThatThrownBy(() -> retry.execute(slow)).isInstanceOf(BudgetExhaustedException.class);
        assertThat(calls).hasValue(1);
    }

    @Test
    void retryAfterSupportsSecondsAndHttpDate() {
        RetryDelay delay = new RetryDelay(Fixtures.audit(Duration.ofMillis(150)), CLOCK, () -> 0.5);
        assertThat(delay.serverWait(Fixtures.status(503, "2"))).isEqualTo(Duration.ofSeconds(2));
        assertThat(delay.serverWait(Fixtures.status(429, "Thu, 22 Oct 2026 12:00:01 GMT")))
                .isEqualTo(Duration.ofSeconds(1));
        assertThat(delay.serverWait(Fixtures.status(503, "Thu, 22 Oct 2026 11:00:00 GMT"))).isZero();
        assertThat(delay.serverWait(Fixtures.status(503, "soon"))).isZero();
        assertThat(delay.afterFailure(1, Fixtures.status(503, "soon"))).isEqualTo(Duration.ofMillis(150));
        assertThat(delay.afterFailure(1, Fixtures.status(503, "2"))).isEqualTo(Duration.ofSeconds(2));
    }

    @Test
    void jitterStaysInBoundsAndBackoffIsCapped() {
        assertThat(new RetryDelay(Fixtures.audit(Duration.ofMillis(150)), CLOCK, () -> 0.0).policyWait(1))
                .isEqualTo(Duration.ofMillis(75));
        assertThat(new RetryDelay(Fixtures.audit(Duration.ofMillis(150)), CLOCK, () -> 1.0).policyWait(1))
                .isEqualTo(Duration.ofMillis(225));
        assertThat(new RetryDelay(Fixtures.audit(Duration.ofMillis(150)), CLOCK, () -> 1.0).policyWait(10))
                .isEqualTo(Duration.ofSeconds(1));
    }
}
