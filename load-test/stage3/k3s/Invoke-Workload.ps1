#Requires -Version 7.5
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateSet('smoke', 'pilot', 'endurance')][string] $Mode,
    [Parameter(Mandatory)][ValidatePattern('^[a-z0-9][a-z0-9-]{0,54}(?<!-)$')][string] $RunId,
    [Parameter(Mandatory)][string] $Kubeconfig,
    [Parameter(Mandatory)][ValidatePattern('^[a-z0-9][a-z0-9-]{0,62}(?<!-)$')][string] $Namespace,
    [string] $WorkDirectory,
    [ValidatePattern('^http://traefik(?:\.kube-system(?:\.svc(?:\.cluster\.local)?)?)?(?::80)?$')]
    [string] $BaseUrl = 'http://traefik.kube-system.svc.cluster.local',
    [ValidateRange(1024, 65535)][int] $PublicPort = 28180,
    [ValidateRange(1024, 65535)][int] $OpsPort = 28181,
    [ValidateRange(1024, 65535)][int] $PrometheusPort = 29090,
    [switch] $AdaptivePolling,
    [switch] $ServerPollHints,
    [switch] $MeasurePollBurst,
    [switch] $PrepareOnly,
    [switch] $EnduranceSmoke,
    [int] $QueueUsers = 5000
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
$Mode = $Mode.ToLowerInvariant()
$endurance = $Mode -eq 'endurance'
if ($EnduranceSmoke -and !$endurance) { throw 'EnduranceSmoke requires endurance mode.' }
if ($Mode -ne 'pilot' -and $PSBoundParameters.ContainsKey('QueueUsers')) { throw 'QueueUsers requires pilot mode.' }
if ($Mode -eq 'pilot' -and $QueueUsers -notin 2500, 5000, 7500, 10000) {
    throw 'K3s pilot requires 2500, 5000, 7500, or 10000 queue users.'
}
if ($AdaptivePolling -and $Mode -ne 'pilot' -and !$endurance) { throw 'Adaptive polling requires pilot mode or endurance mode.' }
if ($ServerPollHints -and $AdaptivePolling) { throw 'Server poll hints and adaptive polling are mutually exclusive.' }
if (($ServerPollHints -or $MeasurePollBurst) -and $Mode -ne 'pilot') {
    throw 'Server poll hints and poll burst measurement require pilot mode.'
}
if ($endurance) { $AdaptivePolling = $true }
$loadTestRoot = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../..'))
$run = Join-Path $loadTestRoot ".work/stage3/runs/$RunId"
if (!$WorkDirectory) { $WorkDirectory = Join-Path $loadTestRoot ".work/stage3/k3s/drivers/$RunId" }
$driver = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($WorkDirectory)
$pgUrl = 'http://fake-pg:8080'
$opsUrl = 'http://ticket-availability:8080'
$remoteWrite = 'http://prometheus:9090/api/v1/write'
$evidenceFiles = 'Common.ps1', 'Seed.ps1', 'Collect.ps1', 'Split.ps1', 'Assertions.ps1',
    'read-evidence.lua', 'read-split-evidence.lua'
$workloadFiles = 'stage1.js', 'schedule.mjs'
. "$PSScriptRoot/runner/Prepare.ps1"
New-RunnerFiles
if ($PrepareOnly) { return }

. "$PSScriptRoot/runner/Observe.ps1"
if ($endurance) { . "$PSScriptRoot/runner/Endurance.ps1" }
$Kubeconfig = (Resolve-Path -LiteralPath $Kubeconfig -ErrorAction Stop).Path
$kubectl = (Get-Command kubectl -CommandType Application | Select-Object -First 1).Source
$node = (Get-Command node -CommandType Application | Select-Object -First 1).Source
$kubeArgs = @('--kubeconfig', $Kubeconfig, '--namespace', $Namespace)
$publicBase = "http://127.0.0.1:$PublicPort"
$operationsBase = "http://127.0.0.1:$OpsPort"
$prometheusBase = "http://127.0.0.1:$PrometheusPort"
$seed = Join-Path $run 'seed.json'
$pod = "$RunId-k6"
$configMap = "$RunId-script"
$image = 'grafana/k6:2.0.0'
if ($Mode -eq 'smoke') { $QueueUsers = 10 }
if ($endurance) { $QueueUsers = if ($EnduranceSmoke) { 10 } else { 10000 } }
$queueVus = [int][Math]::Ceiling($queueUsers / 250.0)
$schedule = @'
import {planFor, periodicRefundWaves} from "./schedule.mjs";
const [mode, count, smokeFlag] = process.argv.slice(1);
const n = Number(count);
const smoke = smokeFlag === "True";
const plan = planFor(mode, mode === "endurance" ? 180000 : 30000, n, n, smoke);
const refundWaves = mode === "endurance" ? periodicRefundWaves(smoke, mode) : undefined;
console.log(JSON.stringify({windows:plan.windows, endMs:plan.endMs, refundWaves}));
'@
Push-Location (Join-Path $driver 'script')
try {
    $plan = & $node --input-type=module -e $schedule $Mode $queueUsers ([string][bool]$EnduranceSmoke) | ConvertFrom-Json -AsHashtable
    if ($LASTEXITCODE -ne 0 -or !$plan.endMs) { throw 'The original workload plan could not be loaded.' }
} finally { Pop-Location }

if (Test-Path -LiteralPath $run) { throw "Run ID already exists: $RunId" }
New-Item -ItemType Directory -Path $run | Out-Null
$metadata = [ordered]@{
    runId = $RunId; mode = $Mode; stage = 3; cacheEnabled = $false
    branch = (git -C $loadTestRoot branch --show-current)
    commit = (git -C $loadTestRoot rev-parse HEAD)
    workingTree = @(git -C $loadTestRoot status --porcelain=v1)
    checkoutCapacity = 10; dbPoolPerProcess = 10; queueUsers = $queueUsers; queueVus = $queueVus
    k6Placement = [ordered]@{
        kind = 'kubernetes'; namespace = $Namespace; pod = $pod; image = $image
        baseUrl = $BaseUrl; pgUrl = $pgUrl; opsUrl = $opsUrl; prometheusRemoteWrite = $remoteWrite
    }
    plan = $plan
    bookingMetricsPlacement = 'Per-Pod Prometheus series. Redis commandstats use separate time-stamped reads.'
    diagnosticsEnabled = $false
    artifacts = [ordered]@{}
}
if ($AdaptivePolling) { $metadata.adaptivePolling = $true }
if ($ServerPollHints) { $metadata.serverPollHints = $true }
if ($MeasurePollBurst) { $metadata.measurePollBurst = $true }
if ($endurance) {
    $fixtureCount = [int]($plan.refundWaves.size | Measure-Object -Sum).Sum
    if ($fixtureCount -ne $(if ($EnduranceSmoke) { 24 } else { 454 })) { throw 'Unexpected endurance refund schedule.' }
    $metadata.enduranceSmoke = [bool]$EnduranceSmoke
    $metadata.refundPreparation = [ordered]@{ expected = $fixtureCount }
}
$filesToHash = @(
    $PSCommandPath
    Join-Path $PSScriptRoot 'runner/Prepare.ps1'
    Join-Path $PSScriptRoot 'runner/Observe.ps1'
    if ($endurance) {
        Join-Path $PSScriptRoot 'runner/Endurance.ps1'
        Join-Path $PSScriptRoot 'runner/Assess-Endurance.mjs'
    }
    Join-Path $driver 'Capture.K3s.ps1'
    foreach ($file in $workloadFiles) {
        Join-Path $loadTestRoot "k6/$file"
        Join-Path $driver "script/$file"
    }
    foreach ($file in $evidenceFiles) {
        Join-Path $loadTestRoot "evidence/$file"
        Join-Path $driver "evidence/$file"
    }
)
foreach ($path in $filesToHash) {
    $metadata.artifacts[$path] = (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash
}

$auditStream = Join-Path $run 'audit.live.log'
$forwards = [Collections.Generic.List[System.Diagnostics.Process]]::new()
$podCreated = $false
$configCreated = $false
$logFollower = $null
Save-RunMetadata

try {
    $forwards.Add((Start-KubePortForward 'kube-system' 'traefik' $PublicPort 80))
    $forwards.Add((Start-KubePortForward $Namespace 'ticket-availability' $OpsPort 8080))
    $forwards.Add((Start-KubePortForward $Namespace 'prometheus' $PrometheusPort 9090))
    $metadata.plannedStart = [DateTimeOffset]::UtcNow.AddSeconds(25).ToString('o')
    $seedParameters = if ($endurance) { @{ RefundTotal = 19 * $fixtureCount } } else { @{} }
    $seedStart = [DateTimeOffset]$metadata.plannedStart
    if ($endurance -and !$EnduranceSmoke) { $seedStart = $seedStart.AddMinutes(20) }
    & (Join-Path $driver 'evidence/Seed.ps1') -OutputDirectory $run -StartAt $seedStart `
        -ApiBase $publicBase -OpsBase $operationsBase -Stage3 -RunId $RunId @seedParameters | Out-Host
    $screenings = Get-Content -LiteralPath (Join-Path $run 'screenings.json') -Raw | ConvertFrom-Json -AsHashtable

    $scriptArguments = @($workloadFiles | ForEach-Object { "--from-file=$(Join-Path $driver "script/$_")" })
    & $kubectl @kubeArgs create configmap $configMap @scriptArguments | Out-Host
    if ($LASTEXITCODE -ne 0) { throw "Cannot create workload ConfigMap $configMap." }
    $configCreated = $true

    $containerEnvironment = [ordered]@{
        MODE = $Mode; RUN_ID = $RunId; QUEUE_USERS = [string]$queueUsers; QUEUE_VUS = [string]$queueVus
        WARMUP_SECONDS = '30'; SCREENINGS = (ConvertTo-Json -InputObject $screenings -Compress)
        BASE_URL = $BaseUrl; PG_URL = $pgUrl; OPS_URL = $opsUrl
        STAGE3 = 'true'; STAGE3_K3S = 'true'; STAGE3_TRACE = 'true'; DIRECT_AVAILABILITY = 'false'
        SUMMARY_PATH = '/work/summary.json'; K6_PROMETHEUS_RW_SERVER_URL = $remoteWrite
        K6_PROMETHEUS_RW_TREND_AS_NATIVE_HISTOGRAM = 'true'; K6_PROMETHEUS_RW_PUSH_INTERVAL = '5s'
    }
    if ($AdaptivePolling) { $containerEnvironment.ADAPTIVE_POLLING = 'true' }
    if ($ServerPollHints) { $containerEnvironment.SERVER_POLL_HINTS = 'true' }
    if ($MeasurePollBurst) { $containerEnvironment.MEASURE_POLL_BURST = 'true' }
    if ($endurance) {
        $containerEnvironment.WARMUP_SECONDS = if ($EnduranceSmoke) { '30' } else { '180' }
        $containerEnvironment.PERIODIC_SMOKE = ([bool]$EnduranceSmoke).ToString().ToLowerInvariant()
        $containerEnvironment.PERIODIC_FIXTURES = '/work/refund-fixtures.json'
    }
    $command = @'
while [ ! -f /work/start ]; do sleep 0.1; done
k6 run --include-system-env-vars --no-color --quiet --log-format=raw --log-output=stdout --out=experimental-prometheus-rw /script/stage1.js
code=$?
printf '\nK6_EXIT %s %s\n' "$code" "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
exec sleep 600
'@ -replace '\r\n', "`n"
    $manifest = @{
        apiVersion = 'v1'; kind = 'Pod'
        metadata = @{ name = $pod; namespace = $Namespace; labels = @{ app = 'k6'; 'ticketing-load-run' = $RunId } }
        spec = @{
            restartPolicy = 'Never'; automountServiceAccountToken = $false
            securityContext = @{ fsGroup = 12345 }
            containers = @(@{
                name = 'k6'; image = $image; imagePullPolicy = 'IfNotPresent'
                command = @('/bin/sh', '-c', $command)
                env = @($containerEnvironment.GetEnumerator() | ForEach-Object { @{ name = $_.Key; value = $_.Value } })
                volumeMounts = @(@{ name = 'script'; mountPath = '/script'; readOnly = $true }, @{ name = 'work'; mountPath = '/work' })
            })
            volumes = @(@{ name = 'script'; configMap = @{ name = $configMap } }, @{ name = 'work'; emptyDir = @{} })
        }
    }
    $manifestPath = Join-Path $run 'k6-pod.json'
    Save-RunnerJson $manifestPath $manifest
    & $kubectl @kubeArgs create -f $manifestPath | Out-Host
    if ($LASTEXITCODE -ne 0) { throw "Cannot create workload Pod $pod." }
    $podCreated = $true
    & $kubectl @kubeArgs wait --for=condition=Ready "pod/$pod" --timeout=120s | Out-Host
    if ($LASTEXITCODE -ne 0) { throw "Workload Pod $pod did not become Ready." }
    $podState = & $kubectl @kubeArgs get "pod/$pod" -o json | ConvertFrom-Json
    $metadata.k6Placement.imageId = $podState.status.containerStatuses[0].imageID
    $metadata.k6 = (& $kubectl @kubeArgs exec "pod/$pod" -- k6 version) -join ' '
    if ($LASTEXITCODE -ne 0 -or $metadata.k6 -notmatch '^k6 v2\.0\.0(?:\+[0-9A-Za-z.-]+)?(?:\s|$)') {
        throw "Unexpected k6 version in $($pod): $($metadata.k6)"
    }
    if ($endurance) { Prepare-EnduranceRefunds }
    Save-RunMetadata
    $logFollower = Start-KubeClient @('--namespace', $Namespace, 'logs', '--follow', "pod/$pod") $auditStream (Join-Path $run 'k6-logs-client.stderr.log')

    Wait-Until ([DateTimeOffset]$metadata.plannedStart).ToUnixTimeMilliseconds()
    $metadata.launchedAt = [DateTimeOffset]::UtcNow.ToString('o')
    & $kubectl @kubeArgs exec "pod/$pod" -- touch /work/start
    if ($LASTEXITCODE -ne 0) { throw 'Could not start the owned k6 Pod workload.' }
    Write-Output "Run $RunId started in $Namespace/$pod. Evidence directory $run"
    $clock = Wait-ForPodLog 'AUDIT (\{.*"type":"stage2_clock".*\})' 30
    $metadata.queueStartMs = [long](($clock.Matches[0].Groups[1].Value | ConvertFrom-Json).queueStartMs)
    $metadata.drainEndMs = $metadata.queueStartMs + $plan.endMs
    if ($endurance) { $monitorEndurance = $true }
    if ($Mode -eq 'pilot' -or $endurance) {
        $stable = $plan.windows | Where-Object phase -eq 'stable'
        $metadata.stableStartMs = $metadata.queueStartMs + $stable.startMs
        $metadata.stableEndMs = $metadata.queueStartMs + $stable.endMs
    }
    Save-RunMetadata

    $liveOffsets = if ($endurance) {
        if ($EnduranceSmoke) { 40, 70 } else { @(120; 1..11 | ForEach-Object { 180 + $_ * 300 }; 2020; 3740) | Sort-Object }
    } elseif ($Mode -eq 'smoke') { 20, 34 } else { 90 }
    if ($Mode -eq 'pilot' -or $endurance) {
        Wait-Until $metadata.stableStartMs
        Save-CounterSnapshot 'stable-start' $metadata.stableStartMs
    }
    foreach ($seconds in $liveOffsets) {
        Wait-Until ($metadata.queueStartMs + $seconds * 1000L)
        if ((Read-Store 'Live' "live-$seconds") -ne 0) {
            $metadata.stoppedFor = "live-$seconds"
            throw "Live integrity check failed. See live-$seconds.json."
        }
    }
    if ($Mode -eq 'pilot' -or $endurance) {
        Wait-Until $metadata.stableEndMs
        Save-CounterSnapshot 'stable-end' $metadata.stableEndMs
    }
    Wait-Until $metadata.drainEndMs
    $monitorEndurance = $false
    if ($endurance) { Save-EnduranceDrain }
    $metadata.integrityRequestedAt = [DateTimeOffset]::UtcNow.ToString('o')
    $metadata.integrityExit = Read-Store 'Settled' 'settled'
    Save-RunMetadata

    $exitLine = Wait-ForPodLog '^K6_EXIT (\d+) (\S+)\s*$' 25
    $metadata.k6Exit = [int]$exitLine.Matches[0].Groups[1].Value
    $metadata.loadStoppedAt = ([DateTimeOffset]$exitLine.Matches[0].Groups[2].Value).ToString('o')
    $summary = & $kubectl @kubeArgs exec "pod/$pod" -- cat /work/summary.json
    if ($LASTEXITCODE -ne 0) { throw "k6 summary is missing. Exit status $($metadata.k6Exit)." }
    $summary | Set-Content -LiteralPath (Join-Path $run 'summary.json') -Encoding utf8
    Save-RunMetadata
    Save-WorkloadAudit
    & (Join-Path $driver 'Capture.K3s.ps1') -Stage3 -RunId $RunId
    if ($endurance -and !$EnduranceSmoke) { Save-EnduranceWindows }
    if ($Mode -eq 'pilot') {
        & $node (Join-Path $loadTestRoot 'stage2/Report.mjs') run $run | Out-Host
        if ($LASTEXITCODE -ne 0) { throw "Pilot assessment could not be calculated. See $run." }
        $assessment = Get-Content -LiteralPath (Join-Path $run 'assessment.json') -Raw | ConvertFrom-Json
        if (!$assessment.valid) { throw "K3s pilot did not pass. See $run/assessment.json and settled.json." }
    }
    if ($endurance) {
        $assessmentPath = Join-Path $run 'assessment.json'
        & $node (Join-Path $PSScriptRoot 'runner/Assess-Endurance.mjs') $run |
            Set-Content -LiteralPath $assessmentPath -Encoding utf8
        if ($LASTEXITCODE -ne 0) { throw "Endurance assessment could not be calculated. See $run." }
        $assessment = Get-Content -LiteralPath $assessmentPath -Raw | ConvertFrom-Json
        if (!$assessment.passed) { Write-Warning "Endurance missed acceptance checks ($($assessment.failures -join ', ')). See $assessmentPath." }
    }
    if ($metadata.k6Exit -ne 0 -or $metadata.integrityExit -ne 0) {
        throw "K3s $Mode did not pass k6 and settlement checks. See $run."
    }
    Write-Output "Run $RunId completed and passed settlement."
} catch {
    $metadata.error = $_.Exception.Message
    throw
} finally {
    if ($logFollower -and !$logFollower.HasExited) { Stop-Process -InputObject $logFollower -ErrorAction SilentlyContinue }
    if ($podCreated) {
        try { Save-WorkloadAudit } catch { Write-Warning $_.Exception.Message }
        & $kubectl @kubeArgs delete "pod/$pod" --wait=false | Out-Null
        if ($LASTEXITCODE -ne 0) { Write-Warning "Could not delete owned Pod $pod." }
    }
    if ($configCreated) {
        & $kubectl @kubeArgs delete "configmap/$configMap" --wait=false | Out-Null
        if ($LASTEXITCODE -ne 0) { Write-Warning "Could not delete owned ConfigMap $configMap." }
    }
    foreach ($forward in $forwards) {
        if (!$forward.HasExited) { Stop-Process -InputObject $forward -ErrorAction SilentlyContinue }
    }
    Save-RunMetadata
}
