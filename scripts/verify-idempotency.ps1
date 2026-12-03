param([string]$GatewayUrl = 'http://localhost:8088')

$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\chat-functions.ps1"
$session = & "$PSScriptRoot\bff-login.ps1" -GatewayUrl $GatewayUrl
$reporter = New-ChatProfile $session $GatewayUrl
$reported = New-ChatProfile $session $GatewayUrl
$csrf = Invoke-RestMethod -Uri "$GatewayUrl/bff/csrf" -WebSession $session
$uri = "$GatewayUrl/api/reports/idempotent"
$key = [guid]::NewGuid().ToString()

function Send-Report([string]$Reason, [string]$Key, [switch]$NoCsrf) {
    $headers = @{}
    if ($Key) { $headers['Idempotency-Key'] = $Key }
    if (-not $NoCsrf) { $headers[$csrf.headerName] = $csrf.token }
    $body = @{ reporterId = $reporter; reportedId = $reported; reason = $Reason } | ConvertTo-Json
    Send-Chat -Uri $uri -Method POST -Session $session -Headers $headers -Body $body
}

$first = Send-Report 'spam' $key
Assert-Equal 201 $first.Status 'Первый запрос'
Assert-Equal 'false' $first.Replayed 'Первый Idempotency-Replayed'
$repeat = Send-Report '  spam  ' $key
Assert-Equal 201 $repeat.Status 'Повтор'
Assert-Equal 'true' $repeat.Replayed 'Повторный Idempotency-Replayed'
Assert-Equal $first.Content $repeat.Content 'Тело повтора'
$mismatch = Send-Report 'other' $key
Assert-Equal 422 $mismatch.Status 'Другое тело'
$missing = Send-Report 'spam' ''
Assert-Equal 400 $missing.Status 'Без ключа'
$invalid = Send-Report 'spam' '1-1-1-1-1'
Assert-Equal 400 $invalid.Status 'Неполный UUID'
$denied = Send-Report 'spam' $key -NoCsrf
Assert-Equal 403 $denied.Status 'Без CSRF'

# 10 одновременных запросов с новым ключом
$parallelKey = [guid]::NewGuid().ToString()
$client = New-ChatClient $session
$tasks = foreach ($i in 1..10) {
    $request = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::Post, $uri)
    $null = $request.Headers.TryAddWithoutValidation($csrf.headerName, [string]$csrf.token)
    $null = $request.Headers.TryAddWithoutValidation('Idempotency-Key', $parallelKey)
    $body = @{ reporterId = $reporter; reportedId = $reported; reason = 'parallel' } | ConvertTo-Json
    $request.Content = New-Object System.Net.Http.StringContent($body, [System.Text.Encoding]::UTF8, 'application/json')
    $client.SendAsync($request)
}
$parallel = foreach ($task in $tasks) {
    $r = $task.GetAwaiter().GetResult()
    Assert-Equal 201 ([int]$r.StatusCode) 'Параллельный запрос'
    ($r.Content.ReadAsStringAsync().GetAwaiter().GetResult() | ConvertFrom-Json).id
}
$client.Dispose()
Assert-Equal 1 (@($parallel | Sort-Object -Unique).Count) 'Разные id при параллельных запросах'

# Проверяем базу, а не только ответы
$sql = "SELECT count(*) FROM reports WHERE reporter_id='$reporter'"
$effects = (docker exec chat-postgres psql -U chat_user -d chat_db -tAc $sql).Trim()
Assert-Equal 2 $effects 'Жалобы в базе (обычная и параллельная)'

[pscustomobject]@{
    Status = 'OK'; First = "$($first.Status) replayed=$($first.Replayed)"; Repeat = "$($repeat.Status) replayed=$($repeat.Replayed)"
    Mismatch = $mismatch.Status; MissingKey = $missing.Status; InvalidKey = $invalid.Status; Csrf = $denied.Status
    Parallel = '10 requests -> 1 id'; ReportsInDb = "$effects (1 + 1)"; Key = $key
}
