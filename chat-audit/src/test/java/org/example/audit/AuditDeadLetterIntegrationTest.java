package org.example.audit;

import io.micrometer.core.instrument.MeterRegistry;
import org.example.audit.config.RabbitMQConfig;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Сквозной путь через настоящий RabbitMQ: дубль не создаёт эффекта, битое сообщение уходит в DLQ. */
@SpringBootTest(properties =
        "spring.security.oauth2.resourceserver.jwt.issuer-uri=http://localhost:1/realms/none")
@Testcontainers
class AuditDeadLetterIntegrationTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    @Container
    @ServiceConnection
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:3-management");

    @Autowired
    RabbitTemplate rabbit;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    MeterRegistry registry;

    @Test
    void poisonMessageGoesToDlqAfterThreeAttempts() throws Exception {
        jdbc.update("DELETE FROM processed_messages");
        double attemptsBefore = registry.counter("chat.audit.attempts").count();
        rabbit.send(RabbitMQConfig.EXCHANGE_NAME, "chat.profile.created",
                AuditDeliveryIntegrationTest.message("{\"invalid\":true}"));

        Message dead = waitForDeadLetter();
        assertThat(dead).isNotNull();
        assertThat(new String(dead.getBody())).isEqualTo("{\"invalid\":true}");
        @SuppressWarnings("unchecked")
        List<Map<String, ?>> death = (List<Map<String, ?>>) (List<?>) dead.getMessageProperties().getXDeathHeader();
        assertThat(death).isNotEmpty();
        assertThat(death.get(0).get("queue")).isEqualTo(RabbitMQConfig.AUDIT_QUEUE);
        assertThat(death.get(0).get("reason")).isEqualTo("rejected");
        // одна исходная попытка + два локальных повтора
        assertThat(registry.counter("chat.audit.attempts").count() - attemptsBefore).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_messages", Long.class)).isZero();
    }

    @Test
    void duplicateThroughBrokerIsStoredOnce() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID profileId = UUID.randomUUID();
        Message message = AuditDeliveryIntegrationTest.message(
                AuditDeliveryIntegrationTest.envelope(eventId, profileId, ""));
        rabbit.send(RabbitMQConfig.EXCHANGE_NAME, "chat.profile.created", message);
        rabbit.send(RabbitMQConfig.EXCHANGE_NAME, "chat.profile.created", message);

        long deadline = System.currentTimeMillis() + 10_000;
        while (registry.counter("chat.audit.events", "result", "duplicate").count() < 1
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(100);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_entries WHERE id = ?", Long.class, eventId))
                .isEqualTo(1);
        assertThat(registry.counter("chat.audit.events", "result", "duplicate").count()).isGreaterThanOrEqualTo(1);
    }

    private Message waitForDeadLetter() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            Message message = rabbit.receive(RabbitMQConfig.AUDIT_DLQ);
            if (message != null) {
                return message;
            }
            Thread.sleep(200);
        }
        return null;
    }
}
