param([string]$GatewayUrl = 'http://localhost:8088')

# chat-rest должен быть запущен с профилем limiter-demo
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\chat-functions.ps1"
$session = & "$PSScriptRoot\bff-login.ps1" -GatewayUrl $GatewayUrl
$id = New-ChatProfile $session $GatewayUrl
$series = @(1..8 | ForEach-Object { Get-Activity $session $id $GatewayUrl })
$limited = @($series | Where-Object { $_.Reason -eq 'RATE_LIMIT' }).Count
if ($limited -eq 0) { throw 'RATE_LIMIT не сработал. Запущен ли профиль limiter-demo?' }
Start-Sleep -Seconds 31
$after = Get-Activity $session $id $GatewayUrl
Assert-Equal 'False' $after.Degraded 'После обновления периода'
[pscustomobject]@{ Status = 'OK'; Full = 8 - $limited; RateLimited = $limited; AfterRefresh = "$($after.Http) degraded=$($after.Degraded)" }
