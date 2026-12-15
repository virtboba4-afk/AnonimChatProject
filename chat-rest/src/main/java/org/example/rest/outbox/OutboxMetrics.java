package org.example.rest.outbox;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Метрики Outbox. Gauge читают кэш, который обновляет relay после каждого прохода,
 * поэтому опрос Prometheus не делает SQL-запросов. До первого прохода – NaN.
 */
@Component
public class OutboxMetrics {

    private final AtomicReference<OutboxStore.Stats> last = new AtomicReference<>();
    private final Counter confirmed;
    private final Counter retry;
    private final Clock clock;

    public OutboxMetrics(MeterRegistry registry, Clock clock) {
        this.clock = clock;
        this.confirmed = registry.counter("chat.outbox.publications", "result", "confirmed");
        this.retry = registry.counter("chat.outbox.publications", "result", "retry");
        Gauge.builder("chat.outbox.pending", this, OutboxMetrics::pending).register(registry);
        Gauge.builder("chat.outbox.oldest.age", this, OutboxMetrics::oldestAgeSeconds)
                .baseUnit("seconds").register(registry);
    }

    void published() {
        confirmed.increment();
    }

    void retry() {
        retry.increment();
    }

    void refresh(OutboxStore.Stats stats) {
        last.set(stats);
    }

    double pending() {
        OutboxStore.Stats stats = last.get();
        return stats == null ? Double.NaN : stats.pending();
    }

    double oldestAgeSeconds() {
        OutboxStore.Stats stats = last.get();
        if (stats == null) {
            return Double.NaN;
        }
        Instant oldest = stats.oldestOccurredAt();
        return oldest == null ? 0 : Duration.between(oldest, Instant.now(clock)).toMillis() / 1000.0;
    }
}
