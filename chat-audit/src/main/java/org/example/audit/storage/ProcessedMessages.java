package org.example.audit.storage;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/** Inbox: таблица processed_messages с первичным ключом event_id. */
@Repository
public class ProcessedMessages {

    private final JdbcTemplate jdbc;

    public ProcessedMessages(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Атомарно резервирует eventId. true – этот вызов первым получил право применить эффект,
     * false – событие уже обработано (дубль). Гонку двух доставок разрешает уникальный индекс.
     */
    public boolean claim(UUID eventId, Instant processedAt) {
        return jdbc.update("""
                INSERT INTO processed_messages(event_id, processed_at)
                VALUES (?, ?)
                ON CONFLICT (event_id) DO NOTHING
                """, eventId, Timestamp.from(processedAt)) == 1;
    }
}
