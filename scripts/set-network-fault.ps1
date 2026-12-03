param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('NORMAL', 'LATENCY', 'DISCONNECT')]
    [string]$Mode,
    [string]$ProxyUrl = 'http://127.0.0.1:8474/proxies/audit'
)

# Toxiproxy отклоняет браузерный User-Agent, поэтому задаём свой
$ErrorActionPreference = 'Stop'
$agent = 'chat-lab'
$toxic = 'chat-latency'
$proxy = Invoke-RestMethod -Uri $ProxyUrl -UserAgent $agent
foreach ($name in @($proxy.toxics | ForEach-Object { $_.name } | Where-Object { $_ })) {
    if ($name -ne $toxic) { throw "Посторонний toxic: $name" }
    $null = Invoke-RestMethod -Method Delete -Uri "$ProxyUrl/toxics/$name" -UserAgent $agent
}
$null = Invoke-RestMethod -Method Post -Uri $ProxyUrl -UserAgent $agent -ContentType 'application/json' `
    -Body (@{ enabled = ($Mode -ne 'DISCONNECT') } | ConvertTo-Json)
if ($Mode -eq 'LATENCY') {
    $body = @{ name = $toxic; type = 'latency'; stream = 'downstream'; toxicity = 1.0
        attributes = @{ latency = 1300; jitter = 100 } } | ConvertTo-Json
    $null = Invoke-RestMethod -Method Post -Uri "$ProxyUrl/toxics" -UserAgent $agent -ContentType 'application/json' -Body $body
}
"Network=$Mode"
