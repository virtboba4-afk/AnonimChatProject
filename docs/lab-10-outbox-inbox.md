# Практическая работа № 10. Надёжная доставка событий

## Что сделано

Событие `profile.created` (версия 1) больше не отправляется в RabbitMQ прямо из `ProfileService.create`.

| Сторона | Решение |
|---|---|
| Издатель `chat-rest` | Профиль и строка `outbox_events` (миграция `V3`) пишутся одной транзакцией. `ProfileCreatedEvents.append` — `@Transactional(propagation = MANDATORY)` |
| Relay | `OutboxRelay`: пауза 1000 мс после прохода, партия до 50, `FOR UPDATE SKIP LOCKED`, пауза между попытками 1→30 с, хранится в БД |
| Публикация | Успех = положительный publisher confirm **и** нет return (`mandatory`). Тайм-аут подтверждения 5 с. `messageId = eventId`, persistent |
| Потребитель `chat-audit` | Своя PostgreSQL (`chat-audit-postgres`, порт 5433, Flyway `V1`). Inbox `processed_messages` + `audit_entries` в одной транзакции |
| Повторы и DLQ | 3 попытки (паузы 250 и 500 мс) → отказ без requeue → `chat.events.dlx.v1` → `q.chat.audit.profile.dlq.v1` |
| Контракт | `contracts/asyncapi.yaml` (send), `contracts/audit-asyncapi.yaml` (receive), общая схема `ProfileCreated` |

Очередь аудита — `q.chat.audit.profile.v1`, привязка `chat.profile.#` к `chat.events.exchange`. Старая очередь `q.chat.audit.events` больше не используется (на стенде удалена).

## Метрики

- `chat_outbox_pending`, `chat_outbox_oldest_age_seconds` — кэш, обновляется relay (NaN до первого прохода);
- `chat_outbox_publications_total{result="confirmed|retry"}`;
- `chat_audit_events_total{result="processed|duplicate"}` — только после коммита;
- `chat_audit_attempts_total` — все вызовы обработчика, включая повторы.

## Проверка

```powershell
docker compose up -d
mvn -pl chat-audit,chat-rest -am test '-Dtest=AuditDeliveryIntegrationTest,AuditDeadLetterIntegrationTest,OutboxIntegrationTest' '-Dsurefire.failIfNoSpecifiedTests=false'
# сервисы: chat-audit, chat-rest, chat-gateway
.\scripts\verify-messaging.ps1 | Format-List
```

Ожидается `Status=OK`, `AuditRows=1`, `DuplicatesObserved=2`, `DlqIncrease=1`. Скрипт останавливает и запускает контейнер `chat-rabbitmq` (в `finally`), предварительно проверив имя Compose-проекта. Ручные шаги — функции из `scripts/messaging-functions.ps1` (`Wait-ChatDelivery`, `Get-ChatAuditCount`, `Send-ChatEvent`, `Get-ChatQueueDepth`).

## Регламент DLQ

Владелец — `chat-audit`. Рост `q.chat.audit.profile.dlq.v1` — ошибка контракта или кода; причина в логах `chat-audit`. После исправления сообщение переотправляется в `chat.events.exchange` (дубль отсечёт Inbox), неисправимое удаляется вручную после разбора. Алерт на глубину DLQ не настроен: Prometheus не опрашивает RabbitMQ.

## Ограничения

- Атомарны только «профиль + Outbox» в `chat-rest` и «Inbox + аудит» в `chat-audit`; PostgreSQL и RabbitMQ в одну транзакцию не объединены.
- At-least-once: возможна повторная публикация, порядок не гарантируется.
- `profile.search.started` публикуется напрямую — это не изменение данных.
- `traceparent` хранится в событии для поиска, span link не создаётся.
- Один узел RabbitMQ, classic-очереди, общая учётная запись без TLS — только локальный стенд.
