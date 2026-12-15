package org.example.audit;

import io.micrometer.core.instrument.MeterRegistry;
import org.example.audit.listener.AuditEventListener;
import org.example.audit.listener.ProfileEvent;
import org.example.audit.storage.AuditStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

/** Inbox на реальном PostgreSQL: дубли, гонка доставок, откат и несовместимые сообщения. */
@SpringBootTest(properties = {
        "chat.audit.listener.auto-startup=false",
        "spring.security.oauth2.resourceserver.jwt.issuer-uri=http://localhost:1/realms/none"
})
@Testcontainers
class AuditDeliveryIntegrationTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    @Autowired
    AuditEventListener listener;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    MeterRegistry registry;
    @SpyBean
    AuditStorage storage;

    private final UUID eventId = UUID.randomUUID();
    private final UUID profileId = UUID.randomUUID();

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM audit_entries");
        jdbc.update("DELETE FROM processed_messages");
        reset(storage);
    }

    @Test
    void duplicateDeliveryHasOneLocalEffect() {
        double duplicatesBefore = counter("duplicate");
        Message message = message(envelope(eventId, profileId, ""));

        listener.consume(message);
        listener.consume(message);
        listener.consume(message);

        assertThat(auditRows(eventId)).isEqualTo(1);
        assertThat(inboxRows(eventId)).isEqualTo(1);
        assertThat(counter("duplicate") - duplicatesBefore).isEqualTo(2);
    }

    @Test
    void concurrentDuplicatesAreResolvedByUniqueKey() throws Exception {
        Message message = message(envelope(eventId, profileId, ""));
        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    listener.consume(message);
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> result : results) {
                result.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(auditRows(eventId)).isEqualTo(1);
        assertThat(inboxRows(eventId)).isEqualTo(1);
    }

    @Test
    void failedAuditInsertRollsBackInboxMarker() {
        Message message = message(envelope(eventId, profileId, ""));
        doThrow(new DataIntegrityViolationException("simulated audit insert failure"))
                .when(storage).insert(any(), any(), any(), any(), any(), any(), any(), any());

        assertThatThrownBy(() -> listener.consume(message)).isInstanceOf(DataIntegrityViolationException.class);
        // маркер Inbox откатился вместе с записью аудита
        assertThat(inboxRows(eventId)).isZero();
        assertThat(auditRows(eventId)).isZero();

        reset(storage);
        listener.consume(message); // исправленный повтор применяет событие
        assertThat(inboxRows(eventId)).isEqualTo(1);
        assertThat(auditRows(eventId)).isEqualTo(1);
    }

    @Test
    void invalidMessageIsRejectedWithoutEffect() {
        assertThatThrownBy(() -> listener.consume(message("{\"invalid\":true}")))
                .isInstanceOf(ProfileEvent.InvalidEventException.class);
        assertThatThrownBy(() -> listener.consume(message("not json")))
                .isInstanceOf(ProfileEvent.InvalidEventException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_messages", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_entries", Long.class)).isZero();
    }

    @Test
    void unknownOptionalFieldIsAccepted() {
        String extra = ",\"optionalProducerField\":\"x\"";
        String body = envelope(eventId, profileId, extra).replace("\"age\":30", "\"age\":30,\"language\":\"ru\"");
        listener.consume(message(body));
        assertThat(auditRows(eventId)).isEqualTo(1);
    }

    @Test
    void unsupportedVersionAndMissingIdAreRejected() {
        String v2 = envelope(eventId, profileId, "").replace("\"eventVersion\":1", "\"eventVersion\":2");
        assertThatThrownBy(() -> listener.consume(message(v2))).isInstanceOf(ProfileEvent.InvalidEventException.class);
        String noProfile = envelope(eventId, profileId, "").replace("\"profileId\"", "\"bookId\"");
        assertThatThrownBy(() -> listener.consume(message(noProfile)))
                .isInstanceOf(ProfileEvent.InvalidEventException.class);
        assertThat(auditRows(eventId)).isZero();
    }

    static String envelope(UUID eventId, UUID profileId, String extraMetadata) {
        return """
                {"metadata":{"eventId":"%s","timestamp":"2026-12-10T10:00:00Z","source":"chat-rest",\
                "eventType":"profile.created","eventVersion":1,"subject":"%s",\
                "requestId":"req-1","traceparent":null%s},\
                "payload":{"profileId":"%s","nickname":"lab","preferredLanguage":"en","age":30}}
                """.formatted(eventId, profileId, extraMetadata, profileId).trim();
    }

    static Message message(String body) {
        MessageProperties properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        return new Message(body.getBytes(StandardCharsets.UTF_8), properties);
    }

    private long auditRows(UUID id) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_entries WHERE id = ?", Long.class, id);
    }

    private long inboxRows(UUID id) {
        return jdbc.queryForObject("SELECT count(*) FROM processed_messages WHERE event_id = ?", Long.class, id);
    }

    private double counter(String result) {
        return registry.counter("chat.audit.events", "result", result).count();
    }
}
