package org.example.rest.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Фоновый издатель: забирает из Outbox партию до 50 событий и публикует их.
 * Сетевая отправка идёт вне транзакции БД. Модель доставки – at-least-once.
 */
@Component
@ConditionalOnProperty(name = "chat.outbox.relay.enabled", havingValue = "true", matchIfMissing = true)
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    static final int BATCH_SIZE = 50;

    private final OutboxStore store;
    private final OutboxPublisher publisher;
    private final OutboxMetrics metrics;

    public OutboxRelay(OutboxStore store, OutboxPublisher publisher, OutboxMetrics metrics) {
        this.store = store;
        this.publisher = publisher;
        this.metrics = metrics;
    }

    @Scheduled(fixedDelayString = "${chat.outbox.relay.fixed-delay:1000}")
    public void publishPending() {
        try {
            List<OutboxStore.Pending> batch = store.claimBatch(BATCH_SIZE);
            for (OutboxStore.Pending event : batch) {
                OutboxPublisher.Outcome outcome = publisher.publish(event);
                if (outcome.confirmed()) {
                    store.markPublished(event.id());
                    metrics.published();
                    logEvent("outbox.published", event, null);
                } else {
                    store.recordFailure(event.id(), outcome.error());
                    metrics.retry();
                    logEvent("outbox.retry_scheduled", event, outcome.error());
                }
            }
            metrics.refresh(store.stats());
        } catch (RuntimeException e) {
            log.warn("Outbox relay pass failed: {}", e.toString());
        }
    }

    private void logEvent(String name, OutboxStore.Pending event, String error) {
        try (MDC.MDCCloseable e = MDC.putCloseable("event", name);
             MDC.MDCCloseable id = MDC.putCloseable("eventId", event.id().toString());
             MDC.MDCCloseable attempt = MDC.putCloseable("attempt", String.valueOf(event.attempt()))) {
            if (error == null) {
                log.info("Outbox event published: {} attempt={}", event.id(), event.attempt());
            } else {
                log.warn("Outbox publish failed, retry later: {} attempt={} error={}", event.id(), event.attempt(), error);
            }
        }
    }
}
