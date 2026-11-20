[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^[a-zA-Z0-9_-]{1,64}$')][string] $RunId,
    [switch] $Snapshot,
    [switch] $Stage2,
    [switch] $Stage3
)

$ErrorActionPreference = 'Stop'
if ($Stage2 -and $Stage3) { throw 'Choose a single stage.' }
$workRoot = if ($Stage3) { '.work/stage3' } elseif ($Stage2) { '.work/stage2' } else { '.work' }
$directory = Join-Path $PSScriptRoot "$workRoot/runs/$RunId"
$run = Get-Content -Raw -LiteralPath (Join-Path $directory 'run.json') | ConvertFrom-Json -DateKind Offset
if (!$run.loadStoppedAt) { throw "Run $RunId is still in progress" }
$from = $run.launchedAt.ToUnixTimeMilliseconds() / 1000
$to = $run.loadStoppedAt.ToUnixTimeMilliseconds() / 1000
$server = 'http://127.0.0.1:19090'
$dashboardPath = Join-Path $PSScriptRoot 'grafana/dashboards/stage-1-baseline.json'
$dashboard = Get-Content -Raw -LiteralPath $dashboardPath | ConvertFrom-Json
$step = if ($run.mode -in 'main', 'endurance') { 15 } else { 5 }
function Read-PrometheusRange([string] $panel, [string] $reference, [string] $query) {
    $encoded = [Uri]::EscapeDataString($query)
    $result = Invoke-RestMethod "$server/api/v1/query_range?start=$from&end=$to&step=$step&query=$encoded" -TimeoutSec 30
    [ordered]@{ panel = $panel; ref = $reference; expression = $query; data = $result.data }
}
$ranges = @(
    foreach ($panel in $dashboard.panels | Where-Object type -eq 'timeseries') {
        foreach ($target in $panel.targets) {
            $query = $target.expr.Replace('$__rate_interval', '30s').Replace('$run_id', $RunId)
            Read-PrometheusRange $panel.title $target.refId $query
        }
    }
    if ($Stage3) {
        $jvm = 'job=~"booking|ticket-availability|payments|fake-pg"'
        Read-PrometheusRange '애플리케이션 CPU 점유율' A "process_cpu_usage{$jvm}"
        Read-PrometheusRange '애플리케이션 힙 사용량' A "sum by (job, instance) (jvm_memory_used_bytes{$jvm,area=`"heap`"})"
        Read-PrometheusRange '애플리케이션 GC 정지 시간' A "sum by (job, instance) (rate(jvm_gc_pause_seconds_sum{$jvm}[30s]))"
        Read-PrometheusRange 'DB 풀 상한' A 'hikaricp_connections_max{job=~"ticket-availability|payments"}'
        Read-PrometheusRange 'DB 사용 중 연결' A 'hikaricp_connections_active{job=~"ticket-availability|payments"}'
        Read-PrometheusRange '대기실 처리 경로' A 'ticketing_admission_poll_operations_total{job="booking"}'
        Read-PrometheusRange '대기실 경로별 순번 조회' A 'ticketing_admission_poll_rank_lookups_total{job="booking"}'
    }
)
$visualUrl = "http://127.0.0.1:13000/d/$($dashboard.uid)?from=$([long]($from * 1000))&to=$([long]($to * 1000))&var-run_id=$RunId"
[ordered]@{ runId = $RunId; from = $run.launchedAt; to = $run.loadStoppedAt; stepSeconds = $step; grafana = $visualUrl
    queries = @($ranges) } | ConvertTo-Json -Depth 12 -Compress |
    Set-Content -LiteralPath (Join-Path $directory 'prometheus-ranges.json') -Encoding utf8
Copy-Item -LiteralPath $dashboardPath -Destination (Join-Path $directory 'grafana-dashboard.json')
Write-Output "Grafana: $visualUrl"
if ($Snapshot) {
    $response = Invoke-RestMethod -Method Post "$server/api/v1/admin/tsdb/snapshot?skip_head=false" -TimeoutSec 60
    $name = $response.data.name
    if ($name -notmatch '^[a-zA-Z0-9_-]+$') { throw 'Prometheus returned an invalid snapshot name' }
    $project = if ($Stage3) { $run.composeProject } else { 'ticketing-load' }
    $container = docker compose -p $project -f (Join-Path $PSScriptRoot 'compose.yaml') ps -q prometheus
    if ($LASTEXITCODE -ne 0 -or !$container) { throw 'Prometheus container missing' }
    $snapshotPath = Join-Path $directory 'prometheus-tsdb'
    docker cp "${container}:/prometheus/snapshots/$name" $snapshotPath
    if ($LASTEXITCODE -ne 0) { throw 'Prometheus TSDB export failed' }
    Write-Output "Prometheus TSDB snapshot: $snapshotPath"
}
