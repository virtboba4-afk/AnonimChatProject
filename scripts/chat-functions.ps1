# Подключение: . .\scripts\chat-functions.ps1
$ProgressPreference = 'SilentlyContinue'
Add-Type -AssemblyName System.Net.Http
# Иначе .NET Framework держит не больше двух соединений на хост, и залп не получится
[System.Net.ServicePointManager]::DefaultConnectionLimit = 100

function New-ChatClient($Session) {
    $handler = New-Object System.Net.Http.HttpClientHandler
    $handler.AllowAutoRedirect = $false
    $handler.UseProxy = $false
    if ($Session) { $handler.CookieContainer = $Session.Cookies }
    New-Object System.Net.Http.HttpClient($handler)
}

function Send-Chat {
    param([string]$Uri, [string]$Method = 'GET', [hashtable]$Headers = @{}, [string]$Body, $Session)
    $client = New-ChatClient $Session
    try {
        $request = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::new($Method), $Uri)
        foreach ($key in $Headers.Keys) { $null = $request.Headers.TryAddWithoutValidation($key, [string]$Headers[$key]) }
        if ($Body) {
            $request.Content = New-Object System.Net.Http.StringContent($Body, [System.Text.Encoding]::UTF8, 'application/json')
        }
        $timer = [System.Diagnostics.Stopwatch]::StartNew()
        $response = $client.SendAsync($request).GetAwaiter().GetResult()
        $content = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult()
        $replayed = $null
        $values = $null
        if ($response.Headers.TryGetValues('Idempotency-Replayed', [ref]$values)) { $replayed = @($values)[0] }
        [pscustomobject]@{ Status = [int]$response.StatusCode; Content = $content; Replayed = $replayed; Ms = $timer.ElapsedMilliseconds }
    } finally {
        $client.Dispose()
    }
}

function New-ChatProfile($Session, [string]$GatewayUrl = 'http://localhost:8088') {
    $csrf = Invoke-RestMethod -Uri "$GatewayUrl/bff/csrf" -WebSession $Session
    $body = @{ nickname = 'lab-' + [guid]::NewGuid().ToString('N').Substring(0, 12); age = 30; preferredLanguage = 'en' } | ConvertTo-Json
    $created = Send-Chat -Uri "$GatewayUrl/api/profiles" -Method POST -Session $Session -Headers @{ $csrf.headerName = $csrf.token } -Body $body
    if ($created.Status -ne 201) { throw "Профиль не создан: $($created.Status)" }
    ($created.Content | ConvertFrom-Json).id
}

function Get-Activity($Session, [string]$ProfileId, [string]$GatewayUrl = 'http://localhost:8088') {
    $requestId = [guid]::NewGuid().ToString()
    $r = Send-Chat -Uri "$GatewayUrl/api/profiles/$ProfileId/activity" -Session $Session -Headers @{ 'X-Request-ID' = $requestId }
    $json = $r.Content | ConvertFrom-Json
    [pscustomobject]@{ Http = $r.Status; Degraded = $json.degraded; Reason = $json.reason; Ms = $r.Ms; RequestId = $requestId }
}

function Get-BreakerState([string]$MetricsUrl = 'http://127.0.0.1:9089/actuator/prometheus') {
    $text = (Invoke-WebRequest -UseBasicParsing -Uri $MetricsUrl).Content
    if ($text -is [byte[]]) { $text = [System.Text.Encoding]::UTF8.GetString($text) }
    if ($text -match 'chat_activity_breaker_state\{[^}]*state="(\w+)"[^}]*\} 1\.0') { $Matches[1] } else { 'unknown' }
}

function Get-RequestEvents([string]$RequestId, [string]$LogDir = "$PSScriptRoot\..\runtime-logs") {
    Get-Content "$LogDir\chat-rest.log" -Encoding UTF8 -Tail 3000 |
        Where-Object { $_ -like "*$RequestId*" } | ForEach-Object { $_ | ConvertFrom-Json } |
        Where-Object { $_.event -like 'activity.*' }
}

function Assert-Equal($Expected, $Actual, [string]$What) {
    if ("$Expected" -ne "$Actual") { throw "$What`: ожидалось '$Expected', получено '$Actual'" }
}
