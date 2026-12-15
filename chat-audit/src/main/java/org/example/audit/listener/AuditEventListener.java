package org.example.audit.listener;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.example.audit.config.RabbitMQConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

/**
 * Потребитель событий о профилях. Ack брокеру уходит после выхода из метода,
 * то есть уже после коммита транзакции обработчика (acknowledge-mode auto в Spring AMQP).
 * Исключение -> локальные повторы (3 попытки) -> отказ без requeue -> DLQ.
 */
@Component
public class AuditEventListener {

    private static final Logger log = LoggerFactory.getLogger(AuditEventListener.class);

    private final ProfileEventHandler handler;
    private final ObjectMapper json;
    private final Counter attempts;
    private final Counter processed;
    private final Counter duplicates;

    public AuditEventListener(ProfileEventHandler handler, ObjectMapper json, MeterRegistry registry) {
        this.handler = handler;
        this.json = json;
        this.attempts = registry.counter("chat.audit.attempts");
        this.processed = registry.counter("chat.audit.events", "result", "processed");
        this.duplicates = registry.counter("chat.audit.events", "result", "duplicate");
    }

    @RabbitListener(queues = RabbitMQConfig.AUDIT_QUEUE, containerFactory = "auditListenerFactory")
    public void consume(Message message) {
        attempts.increment();
        ProfileEvent event = ProfileEvent.parse(json, message.getBody());
        ProfileEventHandler.Result result = handler.apply(event);
        // счётчик растёт только после коммита: сбой БД не засчитается как успех
        (result == ProfileEventHandler.Result.PROCESSED ? processed : duplicates).increment();
        try (MDC.MDCCloseable e = MDC.putCloseable("event",
                result == ProfileEventHandler.Result.PROCESSED ? "audit.event.processed" : "audit.event.duplicate");
             MDC.MDCCloseable id = MDC.putCloseable("eventId", event.eventId().toString());
             MDC.MDCCloseable req = MDC.putCloseable("sourceRequestId", String.valueOf(event.requestId()))) {
            log.info("Audit event {}: {} {}", result, event.eventType(), event.eventId());
        }
    }
}
