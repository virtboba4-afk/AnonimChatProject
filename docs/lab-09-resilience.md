# Практическая работа № 9. Защита от отказов

Зависимость: `chat-audit`. Защищаемый ресурс: потоки сервлета `chat-rest`. История активности необязательна, поэтому при сбое возвращается частичный ответ:

```json
{"entries": [], "degraded": true, "reason": "CIRCUIT_OPEN"}
```

Контракт изменился: раньше эндпоинт отдавал массив, теперь объект с полями `entries`, `degraded`, `reason`.

Порядок (`AuditProtection`): `RateLimiter → Bulkhead → CircuitBreaker → Retry → HTTP`. Одна операция занимает один слот и одно разрешение, повтор их не тратит. Локальные отказы не попадают в статистику выключателя. Отказ `CIRCUIT_OPEN` разрешение Rate Limiter всё же расходует. Токен берётся до цепочки.

| Механизм | Настройка |
|---|---|
| Circuit Breaker | окно 10, минимум 5, порог 50 %, OPEN 10 с, 2 пробы |
| Bulkhead | 4 одновременных вызова, без очереди |
| Rate Limiter | 100 в секунду (`limiter-demo`: 2 за 30 с) |

Не маскируются: 400, 401, 403, 404, ошибка токена, ошибки формата, TLS, DNS и ошибки в коде.

Для создания жалобы частичный ответ недопустим: «успешный» ответ без записи означал бы потерю жалобы. Там ошибка возвращается честно, а повтор безопасен по ключу идемпотентности.

Метрики: `chat_activity_results_total{outcome}`, `chat_activity_breaker_state{state}`, `chat_activity_breaker_transitions_total`, `chat_activity_bulkhead_available`, `chat_activity_operations_total`, `chat_activity_attempts_total`, `chat_activity_retries_total`. Дашборд: **Chat Resilience**.

Частичный ответ имеет статус 200, поэтому SLI и алерт работы № 7 теперь считают его сбоем наравне с 5xx.

```powershell
.\scripts\verify-resilience.ps1 | Format-List
mvn -pl chat-rest spring-boot:run "-Dspring-boot.run.profiles=limiter-demo"
.\scripts\verify-rate-limit.ps1 | Format-List
```
