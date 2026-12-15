package org.example.rest.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.example.rest.config.RequestIds;
import org.example.rest.entity.ProfileEntity;
import org.events.EventEnvelope;
import org.events.EventMetadata;
import org.events.ProfilePayload;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

/**
 * Формирует событие profile.created (версия 1) и кладёт его в Outbox.
 * Никаких обращений к RabbitMQ здесь нет: сетевую отправку делает {@link OutboxRelay}.
 */
@Component
public class ProfileCreatedEvents {

    public static final String EVENT_TYPE = "profile.created";
    public static final int EVENT_VERSION = 1;
    public static final String ROUTING_KEY = "chat.profile.created";

    private final OutboxStore store;
    private final ObjectMapper json;
    private final ObjectProvider<Tracer> tracer;
    private final Clock clock;

    public ProfileCreatedEvents(OutboxStore store, ObjectMapper json, ObjectProvider<Tracer> tracer, Clock clock) {
        this.store = store;
        this.json = json;
        this.tracer = tracer;
        this.clock = clock;
    }

    /** MANDATORY: событие можно записать только внутри уже открытой бизнес-транзакции. */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID append(ProfileEntity profile) {
        UUID eventId = UUID.randomUUID();
        Instant occurredAt = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        EventMetadata metadata = new EventMetadata(
                eventId.toString(), occurredAt, "chat-rest", EVENT_TYPE, EVENT_VERSION,
                profile.getId().toString(), MDC.get(RequestIds.MDC_KEY), traceparent());
        ProfilePayload payload = new ProfilePayload(
                profile.getId(), profile.getNickname(), profile.getPreferredLanguage(), profile.getAge());
        try {
            String body = json.writeValueAsString(new EventEnvelope<>(metadata, payload));
            store.insert(eventId, EVENT_TYPE, EVENT_VERSION, ROUTING_KEY, profile.getId().toString(), body, occurredAt);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Не удалось сериализовать событие", e);
        }
        return eventId;
    }

    private String traceparent() {
        Tracer current = tracer.getIfAvailable();
        Span span = current == null ? null : current.currentSpan();
        if (span == null) {
            return null;
        }
        return "00-" + span.context().traceId() + "-" + span.context().spanId() + "-01";
    }
}
