param([string] $RunId = '.*')

$ErrorActionPreference = 'Stop'
$prometheus = 'http://127.0.0.1:19090'
$grafana = 'http://127.0.0.1:13000'
$nginx = 'http://127.0.0.1:18180'
$dashboardFile = Join-Path $PSScriptRoot '../grafana/dashboards/stage-1-baseline.json'
$dashboard = Get-Content -Raw -LiteralPath $dashboardFile | ConvertFrom-Json

$targetStatus = (Invoke-RestMethod "$prometheus/api/v1/targets" -TimeoutSec 5).data.activeTargets
$expectedTargets = [ordered]@{
    'ticket-availability-1' = 'ticket-availability'
    'ticket-availability-2' = 'ticket-availability'
    'payments' = 'payments'
    'fake-pg' = 'fake-pg'
    'redis-exporter:9121' = 'redis'
    'postgres-exporter:9187' = 'postgres'
}
foreach ($instance in $expectedTargets.Keys) {
    $target = @($targetStatus | Where-Object {
        $_.labels.instance -eq $instance -and $_.labels.job -eq $expectedTargets[$instance]
    })
    if ($target.Count -ne 1 -or $target[0].health -ne 'up') {
        throw "Prometheus target $instance is missing or unhealthy. $($target.lastError)"
    }
}
Write-Output 'Prometheus scrape targets up: 6'

$upstreams = @(
    for ($attempt = 0; $attempt -lt 4; $attempt++) {
        $response = Invoke-WebRequest "$nginx/actuator/health" -TimeoutSec 5
        $content = $response.Content
        if ($content -is [byte[]]) { $content = [Text.Encoding]::UTF8.GetString($content) }
        if (($content | ConvertFrom-Json).status -ne 'UP') {
            throw 'Nginx backend is unhealthy.'
        }
        $response.Headers['X-Load-Upstream']
    }
)
if (@($upstreams | Where-Object { $_ -match ':18181$' }).Count -ne 2 -or
    @($upstreams | Where-Object { $_ -match ':18182$' }).Count -ne 2) {
    throw "Expected two successful requests from each Nginx backend, got $upstreams."
}
Write-Output "Nginx round robin: $upstreams"

$password = $env:TICKETING_LOAD_GRAFANA_PASSWORD ?? 'ticketing-load-local'
$auth = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes("admin:$password"))
$provisioned = Invoke-RestMethod "$grafana/api/dashboards/uid/$($dashboard.uid)" `
    -Headers @{ Authorization = "Basic $auth" } -TimeoutSec 5
if ($provisioned.dashboard.panels.Count -ne $dashboard.panels.Count) {
    throw 'Provisioned Grafana dashboard does not match the checked-in panel count.'
}
Write-Output "Grafana provisioned dashboard panels: $($dashboard.panels.Count)"

$sampled = 0
$queries = @($dashboard.panels | Where-Object type -eq 'timeseries' | ForEach-Object targets)
foreach ($query in $queries) {
    $expression = $query.expr.Replace('$__rate_interval', '30s').Replace('$run_id', $RunId)
    $encoded = [Uri]::EscapeDataString($expression)
    $result = Invoke-RestMethod "$prometheus/api/v1/query?query=$encoded" -TimeoutSec 5
    if ($result.status -ne 'success') { throw "PromQL failed: $expression" }
    if ($result.data.result.Count -gt 0) { $sampled++ }
}
Write-Output "PromQL responses: $($queries.Count). Queries with an instant sample: $sampled."

$flags = (Invoke-RestMethod "$prometheus/api/v1/status/flags" -TimeoutSec 5).data
foreach ($flag in @('web.enable-remote-write-receiver', 'web.enable-admin-api')) {
    if ($flags.$flag -ne 'true') { throw "Prometheus flag $flag disabled." }
}
Write-Output 'Prometheus receiver and snapshot API enabled.'
