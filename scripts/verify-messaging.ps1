param(
    [string]$GatewayUrl = 'http://localhost:8088',
    [string]$ExpectedProjectName = 'anonimchatproject'
)

# Работа 10: создание профиля -> Outbox -> RabbitMQ -> Inbox аудита.
# Сценарии: штатная доставка, брокер недоступен, восстановление, дубли, битое сообщение в DLQ.
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\chat-functions.ps1"
. "$PSScriptRoot\messaging-functions.ps1"

# Останавливаем брокер, только если это контейнер нашего Compose-проекта
$labels = docker inspect chat-rabbitmq --format '{{json .Config.Labels}}' | ConvertFrom-Json
$project = $labels.'com.docker.compose.project'
Assert-Equal $ExpectedProjectName $project 'Compose-проект контейнера RabbitMQ'

$session = & "$PSScriptRoot\bff-login.ps1" -GatewayUrl $GatewayUrl

# 1. Штатная доставка
$online = New-ChatProfile $session $GatewayUrl
$delivered = Wait-ChatDelivery $online
Assert-Equal 1 (Get-ChatAuditCount $delivered.id) 'Аудит штатного события'

# 2. Брокер недоступен: команда успешна, событие ждёт в Outbox
try {
    docker compose stop rabbitmq | Out-Null
    $offline = New-ChatProfile $session $GatewayUrl
    Start-Sleep -Seconds 3
    $pending = Get-ChatOutboxEvent $offline
    if ($pending.published_at) { throw 'Событие помечено опубликованным при остановленном брокере' }
} finally {
    docker compose start rabbitmq | Out-Null
}
# 3. После запуска брокера – тот же eventId и ровно одна запись аудита
$recovered = Wait-ChatDelivery $offline 90
Assert-Equal $pending.id $recovered.id 'eventId после восстановления'
Assert-Equal 1 (Get-ChatAuditCount $recovered.id) 'Аудит после восстановления'

# 4. Дубли: дважды публикуем исходный конверт
$duplicatesBefore = Get-ChatDuplicateCount
$null = Send-ChatEvent $recovered.payload
$null = Send-ChatEvent $recovered.payload
Start-Sleep -Seconds 3
Assert-Equal 1 (Get-ChatAuditCount $recovered.id) 'Аудит после дублей'
$duplicates = (Get-ChatDuplicateCount) - $duplicatesBefore
if ($duplicates -lt 2) { throw "Счётчик duplicate вырос на $duplicates, ожидалось 2" }

# 5. Битое сообщение -> 3 попытки -> DLQ
$dlqBefore = Get-ChatQueueDepth
$null = Send-ChatEvent '{"invalid":true}'
$deadline = (Get-Date).AddSeconds(15)
do { Start-Sleep -Milliseconds 500; $dlqAfter = Get-ChatQueueDepth } while ($dlqAfter -le $dlqBefore -and (Get-Date) -lt $deadline)
if ($dlqAfter -le $dlqBefore) { throw 'Битое сообщение не попало в DLQ' }

[pscustomobject]@{
    Status             = 'OK'
    OnlineEvent        = "$($delivered.id) attempts=$($delivered.attempt_count)"
    OfflinePending     = "published_at=null attempts=$($pending.attempt_count)"
    Recovered          = "$($recovered.id) attempts=$($recovered.attempt_count)"
    AuditRows          = Get-ChatAuditCount $recovered.id
    InboxRows          = Get-ChatInboxCount $recovered.id
    DuplicatesObserved = $duplicates
    DlqIncrease        = $dlqAfter - $dlqBefore
}
