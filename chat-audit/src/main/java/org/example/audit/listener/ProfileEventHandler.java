package org.example.audit.listener;

import org.example.audit.storage.AuditStorage;
import org.example.audit.storage.ProcessedMessages;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;

/**
 * Локальный эффект события: маркер Inbox и запись аудита в ОДНОЙ транзакции.
 * Если вставка аудита упадёт, откатится и маркер – исправленный повтор применит событие.
 */
@Service
public class ProfileEventHandler {

    public enum Result { PROCESSED, DUPLICATE }

    private final ProcessedMessages inbox;
    private final AuditStorage storage;
    private final Clock clock;

    public ProfileEventHandler(ProcessedMessages inbox, AuditStorage storage, Clock clock) {
        this.inbox = inbox;
        this.storage = storage;
        this.clock = clock;
    }

    @Transactional
    public Result apply(ProfileEvent event) {
        Instant now = Instant.now(clock);
        if (!inbox.claim(event.eventId(), now)) {
            return Result.DUPLICATE;
        }
        storage.insert(event.eventId(), event.eventType(), event.occurredAt(), event.profileId(), event.nickname(),
                event.requestId(), event.traceparent(), now);
        return Result.PROCESSED;
    }
}
