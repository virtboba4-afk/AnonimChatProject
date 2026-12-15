-- Работа 10: собственная база chat-audit.
-- audit_entries – локальный эффект обработки события,
-- processed_messages – Inbox: id уже применённых событий (защита от дублей).
CREATE TABLE audit_entries (
    id          UUID         PRIMARY KEY,               -- = eventId
    event_type  VARCHAR(100) NOT NULL,
    occurred_at TIMESTAMP WITH TIME ZONE NOT NULL,      -- когда факт произошёл в chat-rest
    profile_id  UUID         NOT NULL,
    nickname    VARCHAR(100),
    request_id  VARCHAR(64),
    traceparent VARCHAR(100),
    received_at TIMESTAMP WITH TIME ZONE NOT NULL       -- когда событие обработал аудит
);

CREATE INDEX idx_audit_entries_profile ON audit_entries (profile_id, occurred_at);

CREATE TABLE processed_messages (
    event_id     UUID PRIMARY KEY,
    processed_at TIMESTAMP WITH TIME ZONE NOT NULL
);
