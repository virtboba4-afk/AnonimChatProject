param([string]$GatewayUrl = 'http://localhost:8088', [string]$TempoUrl = 'http://localhost:3200')

$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\chat-functions.ps1"
$fault = "$PSScriptRoot\set-network-fault.ps1"
$mode = "$PSScriptRoot\set-diagnostic-mode.ps1"
$session = & "$PSScriptRoot\bff-login.ps1" -GatewayUrl $GatewayUrl
$id = New-ChatProfile $session $GatewayUrl

function Read-One { Get-Activity $session $id $GatewayUrl }
function Wait-Closed {
    # HALF_OPEN наступает только от запроса, поэтому шлём пробы сами
    $deadline = (Get-Date).AddSeconds(40)
    do {
        $r = Read-One
        if ((Get-BreakerState) -eq 'closed' -and -not $r.Degraded) { return }
        Start-Sleep -Milliseconds 1500
    } while ((Get-Date) -lt $deadline)
    throw 'Выключатель не замкнулся'
}

try {
    & $fault -Mode NORMAL | Out-Null
    & $mode -Mode NORMAL | Out-Null
    Wait-Closed
    # Заполняем окно успехами, чтобы два сетевых опыта не разомкнули выключатель
    1..10 | ForEach-Object { $null = Read-One }
    $normal = Read-One
    Assert-Equal 200 $normal.Http 'Норма'
    Assert-Equal 'False' $normal.Degraded 'Норма без деградации'

    & $fault -Mode LATENCY | Out-Null
    $slow = Read-One
    Assert-Equal 'DEPENDENCY_TIMEOUT' $slow.Reason 'Задержка'
    & $fault -Mode DISCONNECT | Out-Null
    $down = Read-One
    Assert-Equal 'DEPENDENCY_UNAVAILABLE' $down.Reason 'Обрыв'
    & $fault -Mode NORMAL | Out-Null
    $recovered = Read-One
    Assert-Equal 'False' $recovered.Degraded 'Восстановление сети'

    Start-Sleep -Seconds 2
    $events = @(Get-RequestEvents $slow.RequestId)
    Assert-Equal 2 (@($events | Where-Object { $_.event -eq 'activity.attempt' }).Count) 'Попытки при задержке'
    Assert-Equal 1 (@($events | Where-Object { $_.event -eq 'activity.retry' }).Count) 'Повторы при задержке'
    $traceId = $events[0].traceId
    $spans = @()
    $deadline = (Get-Date).AddSeconds(30)
    do {
        Start-Sleep -Seconds 2
        try { $trace = Invoke-RestMethod -Uri "$TempoUrl/api/traces/$traceId" } catch { continue }
        $rest = @($trace.batches | Where-Object { $_.resource.attributes | Where-Object { $_.key -eq 'service.name' -and $_.value.stringValue -eq 'chat-rest' } })
        $spans = @($rest | ForEach-Object { $_.scopeSpans } | ForEach-Object { $_.spans } |
            Where-Object { $_.kind -eq 'SPAN_KIND_CLIENT' -and ($_.attributes | Where-Object { $_.key -eq 'uri' -and $_.value.stringValue -like '*/internal/audit/*' }) })
    } while ($spans.Count -lt 2 -and (Get-Date) -lt $deadline)
    Assert-Equal 2 $spans.Count 'Клиентские спаны попыток'
    Assert-Equal 1 (@($spans | ForEach-Object { $_.parentSpanId } | Sort-Object -Unique).Count) 'Общий родитель попыток'
    Assert-Equal 2 (@($spans | Where-Object { $_.status.code -match 'ERROR' }).Count) 'Спаны с ошибкой'

    & $mode -Mode FAIL -Seconds 90 | Out-Null
    foreach ($i in 1..12) { $open = Read-One; if ($open.Reason -eq 'CIRCUIT_OPEN') { break } }
    Assert-Equal 'CIRCUIT_OPEN' $open.Reason 'Размыкание'
    Assert-Equal 'open' (Get-BreakerState) 'Состояние'
    Start-Sleep -Seconds 1
    $openAttempts = @(Get-RequestEvents $open.RequestId).Count
    Assert-Equal 0 $openAttempts 'Сетевые попытки при OPEN'
    $live = [int](Invoke-WebRequest -UseBasicParsing -Uri 'http://localhost:8089/livez').StatusCode
    Assert-Equal 200 $live 'livez при OPEN'
    $missing = Send-Chat -Uri "$GatewayUrl/api/profiles/$([guid]::NewGuid())/activity" -Session $session
    Assert-Equal 404 $missing.Status 'Нет профиля при OPEN'
    $direct = Send-Chat -Uri "http://localhost:8089/api/profiles/$id/activity"
    Assert-Equal 401 $direct.Status 'Без токена при OPEN'

    & $mode -Mode NORMAL | Out-Null
    Start-Sleep -Seconds 11
    $probe = Read-One
    Assert-Equal 'False' $probe.Degraded 'Первая проба'
    $half = Get-BreakerState
    Assert-Equal 'half_open' $half 'Состояние после первой пробы'
    $null = Read-One
    $closed = Get-BreakerState
    Assert-Equal 'closed' $closed 'Состояние после второй пробы'

    & $mode -Mode SLOW -Seconds 30 | Out-Null
    $client = New-ChatClient $session
    $tasks = 1..20 | ForEach-Object { $client.GetAsync("$GatewayUrl/api/profiles/$id/activity") }
    $independent = Send-Chat -Uri "$GatewayUrl/api/profiles?size=1" -Session $session
    Assert-Equal 200 $independent.Status 'Список профилей во время залпа'
    $burst = foreach ($task in $tasks) {
        $json = $task.GetAwaiter().GetResult().Content.ReadAsStringAsync().GetAwaiter().GetResult() | ConvertFrom-Json
        if ($json.reason) { $json.reason } else { 'FULL' }
    }
    $client.Dispose()
    $summary = ($burst | Group-Object | Sort-Object Name | ForEach-Object { "$($_.Name)=$($_.Count)" }) -join ', '
    if ($burst -notcontains 'CAPACITY_LIMIT') { throw "Bulkhead не сработал: $summary" }
} finally {
    & $fault -Mode NORMAL | Out-Null
    & $mode -Mode NORMAL | Out-Null
}
Wait-Closed

[pscustomobject]@{
    Status = 'OK'; Normal = "$($normal.Http) $($normal.Ms) ms"
    Latency = "$($slow.Reason) $($slow.Ms) ms, attempts=2"; Disconnect = "$($down.Reason) $($down.Ms) ms"
    Breaker = "closed -> open -> $half -> $closed"; CallsWhenOpen = $openAttempts
    NotMasked = "404=$($missing.Status), 401=$($direct.Status), livez=$live"
    Burst = $summary; IndependentRoute = "$($independent.Status) $($independent.Ms) ms"
    RetryTraceId = $traceId; SlowRequestId = $slow.RequestId
}
