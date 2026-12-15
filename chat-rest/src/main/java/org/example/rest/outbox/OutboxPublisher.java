package org.example.rest.outbox;

import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * Одна попытка публикации события.
 * Успех = положительный publisher confirm И отсутствие return (сообщение нашло очередь).
 */
@Component
public class OutboxPublisher {

    public record Outcome(boolean confirmed, String error) {
        static Outcome ok() {
            return new Outcome(true, null);
        }

        static Outcome failed(String error) {
            return new Outcome(false, error);
        }
    }

    private final RabbitTemplate rabbit;
    private final String exchange;
    private final Duration confirmTimeout;

    public OutboxPublisher(RabbitTemplate rabbit,
                           @Value("${rabbitmq.exchange.name}") String exchange,
                           @Value("${chat.outbox.confirm-timeout:5s}") Duration confirmTimeout) {
        this.rabbit = rabbit;
        this.exchange = exchange;
        this.confirmTimeout = confirmTimeout;
    }

    public Outcome publish(OutboxStore.Pending event) {
        Message message = MessageBuilder.withBody(event.payload().getBytes(StandardCharsets.UTF_8))
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .setContentEncoding("UTF-8")
                .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                .setMessageId(event.id().toString())
                .setHeader("eventType", event.eventType())
                .build();
        CorrelationData correlation = new CorrelationData(event.id().toString());
        try {
            rabbit.send(exchange, event.routingKey(), message, correlation);
            CorrelationData.Confirm confirm = correlation.getFuture()
                    .get(confirmTimeout.toMillis(), TimeUnit.MILLISECONDS);
            if (correlation.getReturned() != null) {
                return Outcome.failed("returned: " + correlation.getReturned().getReplyText());
            }
            if (!confirm.isAck()) {
                return Outcome.failed("nack: " + confirm.getReason());
            }
            return Outcome.ok();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Outcome.failed("interrupted");
        } catch (Exception e) {
            return Outcome.failed(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }
}
