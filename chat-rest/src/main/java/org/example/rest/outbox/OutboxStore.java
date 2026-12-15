package org.example.rest.outbox;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Доступ к таблице outbox_events через JdbcTemplate (участвует в той же JPA-транзакции). */
@Repository
public class OutboxStore {

    public record Pending(UUID id, String routingKey, String eventType, String payload, int attempt) {
    }

    public record Stats(long pending, Instant oldestOccurredAt) {
    }

    static final Duration MIN_BACKOFF = Duration.ofSeconds(1);
    static final Duration MAX_BACKOFF = Duration.ofSeconds(30);

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public OutboxStore(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public void insert(UUID id, String type, int version, String routingKey, String subject,
                       String payload, Instant occurredAt) {
        jdbc.update("""
                INSERT INTO outbox_events
                    (id, event_type, event_version, routing_key, subject, payload, occurred_at, next_attempt_at)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?)
                """, id, type, version, routingKey, subject, payload,
                Timestamp.from(occurredAt), Timestamp.from(occurredAt));
    }

    /**
     * Короткая транзакция до похода в сеть: берём партию, увеличиваем attempt_count
     * и заранее сдвигаем next_attempt_at. Если процесс упадёт во время публикации,
     * расписание повтора уже лежит в PostgreSQL и переживёт перезапуск.
     */
    @Transactional
    public List<Pending> claimBatch(int limit) {
        Instant now = Instant.now(clock);
        List<Pending> batch = jdbc.query("""
                SELECT id, routing_key, event_type, payload::text AS payload, attempt_count
                FROM outbox_events
                WHERE published_at IS NULL AND next_attempt_at <= ?
                ORDER BY occurred_at
                LIMIT ?
                FOR UPDATE SKIP LOCKED
                """, (rs, i) -> new Pending(
                rs.getObject("id", UUID.class), rs.getString("routing_key"), rs.getString("event_type"),
                rs.getString("payload"), rs.getInt("attempt_count") + 1), Timestamp.from(now), limit);
        for (Pending event : batch) {
            jdbc.update("UPDATE outbox_events SET attempt_count = ?, next_attempt_at = ? WHERE id = ?",
                    event.attempt(), Timestamp.from(now.plus(backoff(event.attempt()))), event.id());
        }
        return batch;
    }

    /** Экспоненциальная пауза между попытками публикации: 1, 2, 4 ... 30 секунд. */
    static Duration backoff(int attempt) {
        long seconds = MIN_BACKOFF.toSeconds() << Math.min(Math.max(attempt - 1, 0), 10);
        return seconds >= MAX_BACKOFF.toSeconds() ? MAX_BACKOFF : Duration.ofSeconds(seconds);
    }

    public void markPublished(UUID id) {
        jdbc.update("UPDATE outbox_events SET published_at = ?, last_error = NULL WHERE id = ? AND published_at IS NULL",
                Timestamp.from(Instant.now(clock)), id);
    }

    public void recordFailure(UUID id, String error) {
        String text = error == null ? "unknown" : error.length() > 500 ? error.substring(0, 500) : error;
        jdbc.update("UPDATE outbox_events SET last_error = ? WHERE id = ?", text, id);
    }

    public Stats stats() {
        return jdbc.queryForObject("""
                SELECT count(*) AS pending, min(occurred_at) AS oldest
                FROM outbox_events WHERE published_at IS NULL
                """, (rs, i) -> {
            Timestamp oldest = rs.getTimestamp("oldest");
            return new Stats(rs.getLong("pending"), oldest == null ? null : oldest.toInstant());
        });
    }
}
