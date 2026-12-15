package org.example.audit.storage;

import org.example.audit.model.AuditEntry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Записи аудита в собственной PostgreSQL сервиса (до работы 10 хранились в памяти). */
@Component
public class AuditStorage {

    private static final RowMapper<AuditEntry> ROW = (rs, i) -> new AuditEntry(
            rs.getString("id"), rs.getString("event_type"), rs.getTimestamp("occurred_at").toInstant(),
            rs.getObject("profile_id", UUID.class), rs.getString("nickname"));

    private final JdbcTemplate jdbc;

    public AuditStorage(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(UUID eventId, String eventType, Instant occurredAt, UUID profileId, String nickname,
                       String requestId, String traceparent, Instant receivedAt) {
        jdbc.update("""
                INSERT INTO audit_entries
                    (id, event_type, occurred_at, profile_id, nickname, request_id, traceparent, received_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, eventId, eventType, Timestamp.from(occurredAt), profileId, nickname, requestId, traceparent,
                Timestamp.from(receivedAt));
    }

    public List<AuditEntry> findAll() {
        return jdbc.query("SELECT * FROM audit_entries ORDER BY received_at DESC LIMIT 100", ROW);
    }

    public List<AuditEntry> findByProfileId(UUID profileId) {
        return jdbc.query("SELECT * FROM audit_entries WHERE profile_id = ? ORDER BY occurred_at", ROW, profileId);
    }
}
