#Requires -Version 7.5
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateSet(1, 2)][int] $Stage,
    [Parameter(Mandatory)][string] $ProcessDirectory,
    [ValidatePattern('^[a-zA-Z0-9_-]{1,64}$')][string] $RunId = "periodic-stage$Stage-$([DateTime]::UtcNow.ToString('yyyyMMddTHHmmssZ'))",
    [switch] $Smoke
)

$ErrorActionPreference = 'Stop'
$project = $env:TICKETING_LOAD_COMPOSE_PROJECT
if ($project -notmatch '^[a-z0-9][a-z0-9_-]*$' -or $project -eq 'ticketing-load') {
    throw 'Set TICKETING_LOAD_COMPOSE_PROJECT to the fresh isolated Compose project serving the load-test ports.'
}
$loadTest = Split-Path -Parent $PSScriptRoot
$compose = @('compose', '-p', $project, '-f', (Join-Path $loadTest 'compose.yaml'))
$running = @(docker @compose ps --services --status running)
if ($LASTEXITCODE -ne 0 -or @('postgres', 'redis', 'kafka', 'nginx').Where({ $_ -notin $running }).Count) {
    throw "The isolated Compose project $project must have postgres, redis, kafka and nginx running."
}
$null = Invoke-WebRequest 'http://127.0.0.1:19090/-/ready' -TimeoutSec 5
$k6 = (Get-Command k6.exe).Source
$pwsh = (Get-Process -Id $PID).Path
$entry = Join-Path $loadTest 'k6/stage1.js'
$appsFile = Join-Path $ProcessDirectory 'processes.json'
$apps = @(Get-Content -LiteralPath $appsFile -Raw | ConvertFrom-Json)
if ($apps.Count -ne 4 -or @($apps.port | Sort-Object -Unique) -join ',' -ne '18181,18182,18183,18184') {
    throw "Invalid app manifest $appsFile"
}
foreach ($app in $apps) {
    $process = Get-Process -Id $app.pid
    if ($process.StartTime.ToUniversalTime().Ticks -ne [long]$app.startTicks -or $app.stage2ReplyDrop -or
        ($Stage -eq 2 -and $app.stage2Cell -ne 'D') -or ($Stage -eq 1 -and $app.stage2Cell)) {
        throw "App identity or configuration mismatch for $($app.name) in $appsFile"
    }
}

function Get-NodeMetrics {
    foreach ($port in 18181, 18182) {
        $requestedAt = [DateTimeOffset]::UtcNow.ToString('o')
        $body = (Invoke-WebRequest "http://127.0.0.1:$port/actuator/prometheus" -TimeoutSec 5).Content
        $metrics = @($body -split '\r?\n' | Where-Object { $_ -match '^ticketing_admission_(deduplicate_rank_lookup|batch_entry_window|poll_rank_lookups_total|poll_operations_total)(\{| )' })
        if ($Stage -eq 2) {
            foreach ($flag in 'deduplicate_rank_lookup', 'batch_entry_window') {
                if (!($metrics -match "^ticketing_admission_${flag}(?:\{[^}]*\})? 1(?:\.0+)?(?: |$)")) {
                    throw "Expected $flag=1 at port $port for Stage 2."
                }
            }
            if (!($metrics -match '^ticketing_admission_poll_operations_total\{path="ordinary"\} ')) {
                throw "Rank observation is missing at port $port for Stage 2."
            }
        } elseif ($metrics.Count -ne 0 -or $body -notmatch 'jvm_memory_used_bytes') {
            throw "Expected Stage 1 availability metrics at port $port."
        }
        [ordered]@{ port = $port; requestedAt = $requestedAt; receivedAt = [DateTimeOffset]::UtcNow.ToString('o'); samples = $metrics }
    }
}

$verifiedNodes = @(Get-NodeMetrics)
$queueUsers = if ($Smoke) { 10 } else { 5000 }
$queueVus = if ($Smoke) { 1 } else { 20 }
$mixedStart = if ($Smoke) { 30 } else { 180 }
$mixedEnd = if ($Smoke) { 75 } else { 1620 }
$drain = if ($Smoke) { 35 } else { 180 }
$refundWaves = if ($Smoke) {
    @{ offsetSeconds = 30; count = 6 }, @{ offsetSeconds = 45; count = 12 }, @{ offsetSeconds = 60; count = 6 }
} else {
    foreach ($minute in 3..26) {
        @{ offsetSeconds = $minute * 60; count = $(if ($minute -eq 15) { 100 } else { 6 }) }
    }
}
$refundCount = [int]($refundWaves.ForEach({ $_.count }) | Measure-Object -Sum).Sum
$refundTotal = $refundCount * 19

$run = Join-Path $loadTest ".work/periodic/runs/$RunId"
if (Test-Path -LiteralPath $run) { throw "Run ID already exists: $RunId" }
New-Item -ItemType Directory -Path $run | Out-Null
Copy-Item -LiteralPath $appsFile -Destination (Join-Path $run 'apps.json')
$seed = Join-Path $run 'seed.json'
$seedStart = [DateTimeOffset]::UtcNow
$metadata = [ordered]@{
    runId = $RunId; mode = 'periodic'; stage = $Stage; smoke = [bool]$Smoke; composeProject = $project
    branch = (git branch --show-current); commit = (git rev-parse HEAD); workingTree = @(git status --porcelain=v1)
    k6 = (& $k6 version | Out-String).Trim(); logicalProcessors = [Environment]::ProcessorCount
    checkoutCapacity = 10; dbPoolPerProcess = 10
    queueUsers = $queueUsers; queueVus = $queueVus
    warmupSeconds = $mixedStart; mixedSeconds = $mixedEnd - $mixedStart; drainSeconds = $drain
    refundWaves = $refundWaves; refundTotal = $refundTotal; flagVerification = $verifiedNodes
    refundPreparation = [ordered]@{ expected = $refundCount }
    configFiles = @(foreach ($relative in 'periodic/Run.ps1', 'compose.yaml', 'nginx/default.conf', 'prometheus/prometheus.yml', 'k6/stage1.js', 'k6/schedule.mjs') {
        [ordered]@{ path = $relative; sha256 = (Get-FileHash -LiteralPath (Join-Path $loadTest $relative)).Hash }
    })
}
function Save-Metadata {
    $metadata | ConvertTo-Json -Depth 10 | Set-Content -LiteralPath (Join-Path $run 'run.json') -Encoding utf8
}
Save-Metadata
& (Join-Path $loadTest 'evidence/Seed.ps1') -OutputDirectory $run -StartAt $seedStart -RefundTotal $refundTotal | Out-Host
$screenings = (Get-Content -LiteralPath (Join-Path $run 'screenings.json') -Raw).Trim()

function Save-Metrics([string] $name, [long] $targetMs) {
    $snapshot = [ordered]@{ targetMs = $targetMs; startedAt = [DateTimeOffset]::UtcNow.ToString('o') }
    $snapshot.nodes = @(Get-NodeMetrics)
    $snapshot.redisRequestedAt = [DateTimeOffset]::UtcNow.ToString('o')
    $rawRedis = @(docker @compose exec -T redis redis-cli --raw INFO server commandstats)
    if ($LASTEXITCODE -ne 0 -or !($rawRedis -match '^run_id:')) { throw "Could not capture Redis metrics for $project" }
    $snapshot.redis = @($rawRedis | Where-Object { $_ -match '^run_id:|^cmdstat_(zrank|eval|evalsha):' })
    $snapshot.redisReceivedAt = [DateTimeOffset]::UtcNow.ToString('o')
    $snapshot | ConvertTo-Json -Depth 8 | Set-Content -Encoding utf8 -LiteralPath (Join-Path $run "metrics-$name.json")
}

function Save-ProcessSample {
    $processes = @(Get-Process -Id $processIds -ErrorAction SilentlyContinue | ForEach-Object {
        @{ pid = $_.Id; cpuSeconds = $_.CPU; workingSetBytes = $_.WorkingSet64; threads = $_.Threads.Count }
    })
    @{ utc = [DateTimeOffset]::UtcNow.ToString('o'); processes = $processes } | ConvertTo-Json -Depth 4 -Compress |
        Add-Content -LiteralPath (Join-Path $run 'host-processes.jsonl') -Encoding utf8
}

function Collect-StoreEvidence([string] $name, [string] $phase, [string[]] $requirements = @()) {
    & $pwsh -NoProfile -File (Join-Path $loadTest 'evidence/Collect.ps1') -SeedPath $seed `
        -OutputPath (Join-Path $run "$name.json") -Phase $phase @requirements | Out-Host
    return $LASTEXITCODE
}

function Read-PreparedRefunds([string] $path, [string] $screeningId) {
    foreach ($line in (Select-String -LiteralPath $path -Pattern 'AUDIT (\{.*"type":"refund_fixture".*\})')) {
        $fixture = $line.Matches[0].Groups[1].Value | ConvertFrom-Json -DateKind String
        if ($fixture.outcome -ne 'issued') { continue }
        if ($fixture.runId -ne $RunId -or $fixture.screeningId -ne $screeningId -or
            $fixture.issuedQuantity -ne 19 -or $fixture.validQuantity -ne 19 -or
            [string]::IsNullOrWhiteSpace($fixture.reservationId) -or [string]::IsNullOrWhiteSpace($fixture.buyerId)) {
            throw 'Issued refund fixture is missing matching purchase evidence.'
        }
        $fixture
    }
}

$environment = @{
    MODE = 'periodic'; RUN_ID = $RunId; QUEUE_USERS = "$queueUsers"; QUEUE_VUS = "$queueVus"; SCREENINGS = $screenings
    STAGE2 = 'true'; PERIODIC_SMOKE = $Smoke.IsPresent.ToString().ToLowerInvariant(); DIRECT_AVAILABILITY = 'false'
    BASE_URL = 'http://127.0.0.1:18180'; PG_URL = 'http://127.0.0.1:18184'; OPS_URL = 'http://127.0.0.1:18181'
    SUMMARY_PATH = 'summary.json'; K6_PROMETHEUS_RW_SERVER_URL = 'http://127.0.0.1:19090/api/v1/write'
    K6_PROMETHEUS_RW_TREND_AS_NATIVE_HISTOGRAM = 'true'; K6_PROMETHEUS_RW_PUSH_INTERVAL = '5s'
}

$prepEnvironment = $environment.Clone()
$prepEnvironment.MODE = 'periodic-prep'
$prepEnvironment.SUMMARY_PATH = 'prep-summary.json'
$prepArgs = @('run', '--no-color', '--quiet', '--log-format=raw', '--log-output=file=prep-audit.log', "`"$entry`"")
$prepMetadata = $metadata.refundPreparation
$prepStarted = [DateTimeOffset]::UtcNow
$prepMetadata.startedAt = $prepStarted.ToString('o')
Save-Metadata
$prep = Start-Process -FilePath $k6 -ArgumentList $prepArgs -WorkingDirectory $run -Environment $prepEnvironment `
    -WindowStyle Hidden -PassThru -RedirectStandardOutput (Join-Path $run 'prep-k6.stdout.log') `
    -RedirectStandardError (Join-Path $run 'prep-k6.stderr.log')
$prepMetadata.k6Pid = $prep.Id
Save-Metadata
Write-Output "Run $RunId is preparing $refundCount refund purchases, k6 PID $($prep.Id). Evidence: $run"
try {
    while (!$prep.WaitForExit(5000)) {
        if ([DateTimeOffset]::UtcNow -gt $prepStarted.AddMinutes(22)) {
            throw "Refund preparation timed out; see $run"
        }
    }
} finally {
    if (!$prep.HasExited) {
        Stop-Process -Id $prep.Id -ErrorAction SilentlyContinue
        $prep.WaitForExit(10000) | Out-Null
    }
    $prepFinished = [DateTimeOffset]::UtcNow
    $prepMetadata.finishedAt = $prepFinished.ToString('o')
    $prepMetadata.elapsedSeconds = ($prepFinished - $prepStarted).TotalSeconds
    $prepMetadata.k6Exit = $prep.ExitCode
    Save-Metadata
}
if ($prep.ExitCode -ne 0) { throw "Refund preparation k6 exited with code $($prep.ExitCode); see $run" }

$refundScreening = ($screenings | ConvertFrom-Json).refund
$fixtures = @(Read-PreparedRefunds (Join-Path $run 'prep-audit.log') $refundScreening | Sort-Object fixtureId)
$prepMetadata.issued = $fixtures.Count
Save-Metadata
if ($fixtures.Count -ne $refundCount -or ($fixtures.fixtureId -join ',') -ne ((0..($refundCount - 1)) -join ',') -or
    @($fixtures.reservationId | Sort-Object -Unique).Count -ne $refundCount -or
    @($fixtures.buyerId | Sort-Object -Unique).Count -ne $refundCount) {
    throw "Expected $refundCount distinct issued refund fixtures; found $($fixtures.Count). See prep-audit.log."
}
$prepMetadata.integrityExit = Collect-StoreEvidence 'prep-settled' 'Settled'
Save-Metadata
if ($prepMetadata.integrityExit -ne 0) { throw "Refund preparation integrity failed; see $run" }
$prepEvidence = Get-Content -LiteralPath (Join-Path $run 'prep-settled.json') -Raw | ConvertFrom-Json
if ($prepEvidence.screenings.refund.issued -ne $refundTotal) {
    throw "Expected $refundTotal valid tickets on the refund screening after preparation; see prep-settled.json."
}
$fixturePath = Join-Path $run 'refund-fixtures.json'
ConvertTo-Json -InputObject $fixtures -Depth 10 -Compress | Set-Content -LiteralPath $fixturePath -Encoding utf8
$environment.PERIODIC_FIXTURES = $fixturePath
$launchAt = [DateTimeOffset]::UtcNow.AddSeconds(5)
$lastWaveAt = $launchAt.AddSeconds($refundWaves[-1].offsetSeconds + 20)
$earliestDeadline = ($fixtures.ForEach({ [DateTimeOffset]::Parse($_.cancellationDeadline) }) |
    Sort-Object | Select-Object -First 1)
$prepMetadata.earliestCancellationDeadline = $earliestDeadline.ToString('o')
$prepMetadata.requiredCancellationDeadline = $lastWaveAt.ToString('o')
$prepMetadata.ready = $earliestDeadline -gt $lastWaveAt
$metadata.plannedStart = $launchAt.ToString('o')
Save-Metadata
if (!$prepMetadata.ready) { throw "Refund cancellation eligibility ends before the last wave; see run.json." }

$delay = ($launchAt - [DateTimeOffset]::UtcNow).TotalMilliseconds
if ($delay -gt 0) { Start-Sleep -Milliseconds ([int]$delay) }
$metadata.launchedAt = [DateTimeOffset]::UtcNow.ToString('o')
$arguments = @('run', '--no-color', '--quiet', '--log-format=raw', '--log-output=file=audit.log',
    '--out=experimental-prometheus-rw', "`"$entry`"")
$load = Start-Process -FilePath $k6 -ArgumentList $arguments -WorkingDirectory $run -Environment $environment `
    -WindowStyle Hidden -PassThru -RedirectStandardOutput (Join-Path $run 'k6.stdout.log') `
    -RedirectStandardError (Join-Path $run 'k6.stderr.log')
$processIds = @($load.Id) + $apps.pid
$metadata.k6Pid = $load.Id
$audit = Join-Path $run 'audit.log'
Write-Output "Run $RunId started, k6 PID $($load.Id). Evidence: $run"

try {
    Save-Metadata
    Save-ProcessSample
    $clockDeadline = [DateTimeOffset]::UtcNow.AddSeconds(20)
    do {
        if ($load.HasExited -or [DateTimeOffset]::UtcNow -gt $clockDeadline) { throw 'Missing k6 scenario clock in audit.log' }
        Start-Sleep -Milliseconds 100
        $marker = if (Test-Path -LiteralPath $audit) {
            Select-String -LiteralPath $audit -Pattern 'AUDIT (\{.*"type":"stage2_clock".*\})' | Select-Object -First 1
        }
    } until ($marker)
    $queueStartMs = [long](($marker.Matches[0].Groups[1].Value | ConvertFrom-Json).queueStartMs)
    if ($queueStartMs -le 0) { throw 'Invalid queueStartMs in k6 scenario clock' }
    $metadata.queueStartMs = $queueStartMs
    $metadata.mixedStartMs = $queueStartMs + $mixedStart * 1000L
    $metadata.mixedEndMs = $queueStartMs + $mixedEnd * 1000L
    foreach ($wave in $refundWaves) { $wave.timeMs = $queueStartMs + $wave.offsetSeconds * 1000L }
    Save-Metadata
    if ($earliestDeadline.ToUnixTimeMilliseconds() -le $refundWaves[-1].timeMs) {
        throw 'Refund cancellation eligibility ends before the final scheduled wave.'
    }

    $targets = @(
        @{ offset = $mixedStart; snapshot = 'mixed-start'; metrics = $true }
        @{ offset = $mixedEnd; snapshot = 'mixed-end'; metrics = $true }
    )
    $liveOffsets = if ($Smoke) { 20, 90 } else { 120, 620, 940, 1400, 1740 }
    $targets += foreach ($offset in $liveOffsets) { @{ offset = $offset; snapshot = "live-$offset" } }
    foreach ($target in ($targets | Sort-Object { $_.offset })) {
        $targetMs = $queueStartMs + $target.offset * 1000L
        while (!$load.HasExited) {
            $remaining = $targetMs - [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
            if ($remaining -le 0) { break }
            Save-ProcessSample
            Start-Sleep -Milliseconds ([int][Math]::Min(5000, $remaining))
        }
        if ($load.HasExited) { throw "k6 exited before $($target.snapshot)." }
        if ($target.metrics) {
            Save-Metrics $target.snapshot $targetMs
        } elseif ((Collect-StoreEvidence $target.snapshot Live) -ne 0) {
            $metadata.stoppedFor = $target.snapshot
            throw "Live integrity check failed; see $($target.snapshot).json"
        }
    }
    while (!$load.WaitForExit(5000)) { Save-ProcessSample }
    if ($load.ExitCode -ne 0) { throw "k6 exited with code $($load.ExitCode); see $run" }
} finally {
    if (!$load.HasExited) {
        Stop-Process -Id $load.Id -ErrorAction SilentlyContinue
        $load.WaitForExit(10000) | Out-Null
    }
    $metadata.k6Exit = $load.ExitCode
    $metadata.loadStoppedAt = [DateTimeOffset]::UtcNow.ToString('o')
    Save-Metadata
    $metadata.integrityExit = Collect-StoreEvidence 'settled' 'Settled' @('-RequireNormalPurchases')
    Save-Metadata
}
if ($metadata.integrityExit -ne 0) { throw "Settled integrity check failed; see $run" }
Write-Output "Run $RunId finished with a settled store. Evidence: $run"
