# Работа 10. Подключение: . .\scripts\messaging-functions.ps1
# Административные проверки двух НЕЗАВИСИМЫХ баз (chat-rest и chat-audit) и диагностика RabbitMQ.
# Приложения в чужие базы не ходят – это делает только этот скрипт для лабораторной проверки.
$ProgressPreference = 'SilentlyContinue'

$script:RabbitApi = 'http://localhost:15672/api'
$script:RabbitAuth = 'Basic ' + [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes('course_user:course_password'))

function Invoke-ChatSql([string]$Container, [string]$User, [string]$Db, [string]$Sql) {
    $out = docker exec $Container psql -U $User -d $Db -tAc $Sql
    if ($LASTEXITCODE -ne 0) { throw "psql в $Container завершился с ошибкой" }
    $out
}

function Get-ChatOutboxEvent([string]$ProfileId) {
    $sql = "SELECT row_to_json(t) FROM (SELECT id, event_type, attempt_count, published_at, next_attempt_at, last_error, payload::text AS payload FROM outbox_events WHERE subject = '$ProfileId' ORDER BY occurred_at DESC LIMIT 1) t"
    $row = Invoke-ChatSql chat-postgres chat_user chat_db $sql
    if ($row) { $row | ConvertFrom-Json }
}

function Get-ChatAuditCount([string]$EventId) {
    [int](Invoke-ChatSql chat-audit-postgres audit audit "SELECT count(*) FROM audit_entries WHERE id = '$EventId'")
}

function Get-ChatInboxCount([string]$EventId) {
    [int](Invoke-ChatSql chat-audit-postgres audit audit "SELECT count(*) FROM processed_messages WHERE event_id = '$EventId'")
}

function Wait-ChatDelivery([string]$ProfileId, [int]$Seconds = 70) {
    # ждём одновременно: published_at в Outbox и одну строку аудита
    $deadline = (Get-Date).AddSeconds($Seconds)
    do {
        $event = Get-ChatOutboxEvent $ProfileId
        if ($event -and $event.published_at -and (Get-ChatAuditCount $event.id) -eq 1) { return $event }
        Start-Sleep -Milliseconds 500
    } while ((Get-Date) -lt $deadline)
    throw "Событие профиля $ProfileId не доставлено за $Seconds с"
}

function Get-ChatAuditMetric([string]$Name, [string]$Result) {
    $text = (Invoke-WebRequest -UseBasicParsing -Uri 'http://127.0.0.1:9081/actuator/prometheus').Content
    if ($text -is [byte[]]) { $text = [Text.Encoding]::UTF8.GetString($text) }
    $pattern = if ($Result) { "(?m)^$Name\{[^}]*result=""$Result""[^}]*\} ([0-9.E+-]+)" } else { "(?m)^$Name(\{[^}]*\})? ([0-9.E+-]+)" }
    if ($text -match $pattern) { [double]$Matches[$Matches.Count - 1] } else { 0 }
}

function Get-ChatDuplicateCount { Get-ChatAuditMetric 'chat_audit_events_total' 'duplicate' }

function Get-ChatQueueDepth([string]$Queue = 'q.chat.audit.profile.dlq.v1') {
    $q = Invoke-RestMethod -Uri "$script:RabbitApi/queues/%2F/$Queue" -Headers @{ Authorization = $script:RabbitAuth }
    [int]$q.messages
}

function Send-ChatEvent([string]$Payload, [string]$RoutingKey = 'chat.profile.created') {
    # Диагностическая публикация через Management API (не публичный API приложения)
    $body = @{
        properties       = @{ content_type = 'application/json'; delivery_mode = 2 }
        routing_key      = $RoutingKey
        payload          = $Payload
        payload_encoding = 'string'
    } | ConvertTo-Json -Depth 4
    $r = Invoke-RestMethod -Method Post -Uri "$script:RabbitApi/exchanges/%2F/chat.events.exchange/publish" `
        -Headers @{ Authorization = $script:RabbitAuth } -ContentType 'application/json' `
        -Body ([Text.Encoding]::UTF8.GetBytes($body))
    if (-not $r.routed) { throw 'Сообщение не попало ни в одну очередь' }
    $r.routed
}
