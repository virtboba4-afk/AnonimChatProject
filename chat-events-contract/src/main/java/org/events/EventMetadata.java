package org.events;

import java.time.Instant;

/**
 * Метаданные конверта события.
 * <p>
 * eventId – стабильный идентификатор факта: задаётся один раз при записи в Outbox
 * и не меняется при повторных публикациях (по нему потребитель отсекает дубли).
 * eventVersion, subject, requestId и traceparent добавлены в работе 10 как
 * необязательные поля: старые потребители их просто игнорируют.
 */
public record EventMetadata(
        String eventId,
        Instant timestamp,
        String source,
        String eventType,
        Integer eventVersion,
        String subject,
        String requestId,
        String traceparent
) {
    /** Короткая форма для событий, которые публикуются напрямую, без Outbox. */
    public EventMetadata(String eventId, Instant timestamp, String source, String eventType) {
        this(eventId, timestamp, source, eventType, null, null, null, null);
    }
}
