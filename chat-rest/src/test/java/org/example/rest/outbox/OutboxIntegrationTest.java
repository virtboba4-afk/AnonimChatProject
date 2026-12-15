package org.example.rest.outbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.example.contract.dto.ProfileRequest;
import org.example.contract.dto.ProfileResponse;
import org.example.rest.client.AuditClient;
import org.example.rest.entity.ProfileEntity;
import org.example.rest.service.ProfileService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

/**
 * Outbox на реальных PostgreSQL и RabbitMQ.
 * Relay в контексте выключен: проходы вызываются из теста вручную.
 */
@SpringBootTest(properties = "chat.outbox.relay.enabled=false")
@Testcontainers
class OutboxIntegrationTest {

    static final String TEST_QUEUE = "q.test.profile.events";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    @Container
    @ServiceConnection
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:3-management");

    @MockBean
    AuditClient auditClient;
    @SpyBean
    OutboxStore store;

    @Autowired
    ProfileService profiles;
    @Autowired
    ProfileCreatedEvents events;
    @Autowired
    OutboxPublisher publisher;
    @Autowired
    OutboxMetrics metrics;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    RabbitTemplate rabbit;
    @Autowired
    RabbitAdmin admin;
    @Autowired
    ObjectMapper json;

    OutboxRelay relay;

    @BeforeEach
    void setUp() {
        reset(store);
        jdbc.update("DELETE FROM outbox_events");
        TopicExchange exchange = new TopicExchange("chat.events.exchange");
        Queue queue = new Queue(TEST_QUEUE, true);
        admin.declareExchange(exchange);
        admin.declareQueue(queue);
        admin.declareBinding(BindingBuilder.bind(queue).to(exchange).with("chat.profile.#"));
        admin.purgeQueue(TEST_QUEUE, false);
        relay = new OutboxRelay(store, publisher, metrics);
    }

    @Test
    void profileAndEventAreCommittedTogether() throws Exception {
        ProfileResponse created = profiles.create(request());

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT id, event_type, subject, published_at, attempt_count, payload::text AS payload "
                        + "FROM outbox_events WHERE subject = ?", created.getId().toString());
        assertThat(row.get("event_type")).isEqualTo("profile.created");
        assertThat(row.get("published_at")).isNull();
        assertThat(row.get("attempt_count")).isEqualTo(0);
        JsonNode envelope = json.readTree((String) row.get("payload"));
        assertThat(envelope.at("/metadata/eventId").asText()).isEqualTo(row.get("id").toString());
        assertThat(envelope.at("/metadata/eventVersion").asInt()).isEqualTo(1);
        assertThat(envelope.at("/payload/profileId").asText()).isEqualTo(created.getId().toString());
    }

    @Test
    void outboxFailureRollsBackProfile() {
        long before = profileCount();
        doThrow(new DataIntegrityViolationException("simulated outbox failure"))
                .when(store).insert(any(), anyString(), anyInt(), anyString(), anyString(), anyString(), any());

        assertThatThrownBy(() -> profiles.create(request())).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(profileCount()).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events", Long.class)).isZero();
    }

    @Test
    void appendRequiresOpenTransaction() {
        ProfileEntity entity = new ProfileEntity();
        entity.setId(UUID.randomUUID());
        entity.setNickname("no-tx");
        entity.setAge(30);
        entity.setPreferredLanguage("en");
        assertThatThrownBy(() -> events.append(entity)).isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void relayPublishesWithConfirmAndStableEventId() {
        ProfileResponse created = profiles.create(request());
        UUID eventId = jdbc.queryForObject("SELECT id FROM outbox_events WHERE subject = ?", UUID.class,
                created.getId().toString());

        relay.publishPending();

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT published_at, attempt_count FROM outbox_events WHERE id = ?", eventId);
        assertThat(row.get("published_at")).isNotNull();
        assertThat(row.get("attempt_count")).isEqualTo(1);
        Message received = rabbit.receive(TEST_QUEUE, 5000);
        assertThat(received).isNotNull();
        assertThat(received.getMessageProperties().getMessageId()).isEqualTo(eventId.toString());

        relay.publishPending(); // опубликованное событие повторно не уходит
        assertThat(rabbit.receive(TEST_QUEUE, 500)).isNull();
    }

    @Test
    void unroutableEventStaysPendingWithBackoff() {
        UUID eventId = UUID.randomUUID();
        Instant now = Instant.now();
        jdbc.update("""
                INSERT INTO outbox_events (id, event_type, event_version, routing_key, subject, payload,
                                           occurred_at, next_attempt_at)
                VALUES (?, 'profile.created', 1, 'nowhere.unrouted', 'x', '{}'::jsonb, ?, ?)
                """, eventId, Timestamp.from(now), Timestamp.from(now));

        relay.publishPending();

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT published_at, attempt_count, next_attempt_at, last_error FROM outbox_events WHERE id = ?",
                eventId);
        // confirm пришёл, но сообщение вернулось (mandatory) – публикация не засчитана
        assertThat(row.get("published_at")).isNull();
        assertThat(row.get("attempt_count")).isEqualTo(1);
        assertThat((String) row.get("last_error")).startsWith("returned");
        assertThat(((Timestamp) row.get("next_attempt_at")).toInstant()).isAfter(now);
    }

    @Test
    void backoffGrowsAndIsCapped() {
        assertThat(OutboxStore.backoff(1).toSeconds()).isEqualTo(1);
        assertThat(OutboxStore.backoff(2).toSeconds()).isEqualTo(2);
        assertThat(OutboxStore.backoff(5).toSeconds()).isEqualTo(16);
        assertThat(OutboxStore.backoff(6).toSeconds()).isEqualTo(30);
        assertThat(OutboxStore.backoff(50).toSeconds()).isEqualTo(30);
    }

    private long profileCount() {
        return jdbc.queryForObject("SELECT count(*) FROM profiles", Long.class);
    }

    private static ProfileRequest request() {
        return new ProfileRequest("outbox-" + UUID.randomUUID().toString().substring(0, 8), 30, "en");
    }
}
