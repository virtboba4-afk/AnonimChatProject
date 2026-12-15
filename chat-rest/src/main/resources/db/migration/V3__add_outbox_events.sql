-- Работа 10: исходящий журнал (Transactional Outbox) сервиса-владельца профилей.
-- Строка пишется в той же транзакции, что и профиль; relay публикует её в RabbitMQ позже.
CREATE TABLE outbox_events (
    id              UUID         PRIMARY KEY,            -- стабильный eventId, не меняется при повторах
    event_type      VARCHAR(100) NOT NULL,
    event_version   INTEGER      NOT NULL,
    routing_key     VARCHAR(200) NOT NULL,
    subject         VARCHAR(100) NOT NULL,               -- id профиля
    payload         JSONB        NOT NULL,               -- готовый конверт, публикуется как есть
    occurred_at     TIMESTAMP WITH TIME ZONE NOT NULL,
    attempt_count   INTEGER      NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMP WITH TIME ZONE NOT NULL,
    published_at    TIMESTAMP WITH TIME ZONE,
    last_error      VARCHAR(500)
);

-- relay выбирает только неопубликованные события, у которых наступило время попытки
CREATE INDEX idx_outbox_pending ON outbox_events (next_attempt_at) WHERE published_at IS NULL;
