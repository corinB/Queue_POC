#Requires -Version 7.5
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateSet('smoke', 'pilot', 'main')][string] $Mode,
    [ValidatePattern('^[a-zA-Z0-9_-]{1,64}$')][string] $RunId = "stage1-$([DateTime]::UtcNow.ToString('yyyyMMddTHHmmssZ'))-$Mode",
    [ValidateRange(10, 10000)][int] $QueueUsers = 1000,
    [ValidateRange(10, 10000)][int] $LowUsers = 5000,
    [ValidateRange(10, 10000)][int] $HighUsers = 10000,
    [ValidateRange(0, 600)][int] $WarmupSeconds = 30,
    [ValidateSet('A', 'B', 'C', 'D')][string] $Stage2Cell,
    [switch] $Stage2Burst,
    [switch] $Stage3,
    [switch] $Trace,
    [switch] $TracePackets
)

$ErrorActionPreference = 'Stop'
if ($Stage2Burst -and (!$Stage2Cell -or $Mode -ne 'pilot')) { throw 'A Stage2 burst requires a cell and pilot mode.' }
if ($Stage2Cell -and $Mode -ne 'main' -and $WarmupSeconds -ne 30) { throw 'Stage2 smoke and pilot use 30 seconds of warmup.' }
if ($Stage3 -and ($Stage2Cell -or $Mode -eq 'main' -or $WarmupSeconds -ne 30)) {
    throw 'Stage3 supports smoke and pilot with 30 seconds of warmup and no Stage2 cell.'
}
if ($Stage3 -and $Mode -eq 'pilot' -and $QueueUsers -notin 2500,5000) {
    throw 'Stage3 pilot requires 2500 or 5000 queue users.'
}
$traceEnabled = $Trace -or $TracePackets
if ($traceEnabled -and !$Stage3) { throw 'Optional tracing requires Stage3.' }
if ($Stage3 -and !$PSBoundParameters.ContainsKey('RunId')) {
    $RunId = "stage3-$([DateTime]::UtcNow.ToString('yyyyMMddTHHmmssZ'))-$Mode"
}
$workRoot = if ($Stage3) { '.work/stage3' } elseif ($Stage2Cell) { '.work/stage2' } else { '.work' }
$run = Join-Path $PSScriptRoot "$workRoot/runs/$RunId"
if (Test-Path -LiteralPath $run) { throw "Run ID already exists: $RunId" }
New-Item -ItemType Directory -Path $run | Out-Null
$seed = Join-Path $run 'seed.json'
$k6 = (Get-Command k6.exe -ErrorAction Stop).Source
$pwsh = (Get-Process -Id $PID).Path
$launchAt = [DateTimeOffset]::UtcNow.AddSeconds(25)
$apps = Join-Path $PSScriptRoot "$workRoot/apps/processes.json"
Copy-Item -LiteralPath $apps -Destination (Join-Path $run 'apps.json')
$configFiles = Get-ChildItem -LiteralPath $PSScriptRoot -Force | Where-Object Name -ne '.work' | ForEach-Object {
    if ($_.PSIsContainer) { Get-ChildItem -LiteralPath $_.FullName -Recurse -File } else { $_ }
}
$metadata = [ordered]@{
    runId = $RunId; mode = $Mode; plannedStart = $launchAt.ToString('o')
    stage = 1; branch = (git branch --show-current); commit = (git rev-parse HEAD)
    workingTree = @(git status --porcelain=v1); k6 = (& $k6 version | Out-String).Trim()
    logicalProcessors = [Environment]::ProcessorCount; checkoutCapacity = 10; dbPoolPerProcess = 10
    configFiles = @($configFiles | ForEach-Object {
        [ordered]@{ path = [IO.Path]::GetRelativePath($PSScriptRoot, $_.FullName); sha256 = (Get-FileHash $_.FullName).Hash }
    })
}
if ($Stage2Cell -or $Stage3) {
    . "$PSScriptRoot/stage2/Observe.ps1"
    if ($Stage3) {
        $runtimePath = Join-Path (Split-Path -Parent $apps) 'runtime.json'
        $runtime = Get-Content -LiteralPath $runtimePath -Raw | ConvertFrom-Json
        if ($runtime.stage -ne 3 -or $runtime.processCount -ne 6 -or $runtime.logicalProcessors -ne 8 -or
            $runtime.heapInitialMiB -ne 512 -or $runtime.heapMaximumMiB -ne 2304 -or
            $runtime.dbConnectionLimit -ne 30 -or $runtime.checkoutCapacity -ne 10 -or
            $runtime.admissionMode -ne 'split' -or $runtime.approvalMode -ne 'inline' -or
            $runtime.checkoutReleaseNotifyEnabled -ne $true -or $runtime.displayCacheEnabled -ne $false -or
            $runtime.screeningTimeCacheEnabled -ne $false) {
            throw 'Stage3 runtime does not match the approved resource and cache settings.'
        }
        Copy-Item -LiteralPath $runtimePath -Destination (Join-Path $run 'runtime.json')
        $metadata.stage = 3
        $metadata.cacheEnabled = $false
        $metadata.diagnosticsEnabled = $traceEnabled
        $metadata.packetCaptureRequested = [bool]$TracePackets
        $metadata.composeProject = $stage2Compose[2]
        $metadata.admissionObservation = @(Get-Stage3NodeMetrics)
    } else {
        $metadata.stage = 2
        $metadata.cell = $Stage2Cell
        $metadata.burst = [bool]$Stage2Burst
        $metadata.flagVerification = @(Get-Stage2NodeMetrics $Stage2Cell)
    }
    if ($Mode -eq 'main') {
        $metadata.lowUsers = $LowUsers
        $metadata.highUsers = $HighUsers
        $shardPopulation = $HighUsers
    } else {
        $metadata.queueUsers = if ($Mode -eq 'smoke') { 10 } else { $QueueUsers }
        $shardPopulation = $metadata.queueUsers
    }
    $metadata.queueVus = [int][Math]::Max(1, [Math]::Ceiling($shardPopulation / 250.0))
}
function Save-Metadata {
    $metadata | ConvertTo-Json -Depth 10 | Set-Content -LiteralPath (Join-Path $run 'run.json') -Encoding utf8
}
Save-Metadata
$seedArguments = @{}
$collectArguments = @()
if ($Stage3) {
    $seedArguments = @{ Stage3 = $true; RunId = $RunId }
    $collectArguments = @('-Stage3', '-RunId', $RunId)
}
& (Join-Path $PSScriptRoot 'evidence/Seed.ps1') -OutputDirectory $run -StartAt $launchAt @seedArguments | Out-Host
$screeningFile = (Get-Content -LiteralPath (Join-Path $run 'screenings.json') -Raw).Trim()
$traceRegistered = $false
$load = $null
$diagnostics = $null

$environment = @{
    MODE = $Mode; RUN_ID = $RunId; QUEUE_USERS = "$QueueUsers"; LOW_USERS = "$LowUsers"; HIGH_USERS = "$HighUsers"
    WARMUP_SECONDS = "$WarmupSeconds"; SCREENINGS = $screeningFile
    BASE_URL = 'http://127.0.0.1:18180'; PG_URL = 'http://127.0.0.1:18184'; OPS_URL = 'http://127.0.0.1:18181'
    SUMMARY_PATH = 'summary.json'; STAGE3_TRACE = $traceEnabled.ToString().ToLowerInvariant()
    K6_PROMETHEUS_RW_SERVER_URL = 'http://127.0.0.1:19090/api/v1/write'
    K6_PROMETHEUS_RW_TREND_AS_NATIVE_HISTOGRAM = 'true'; K6_PROMETHEUS_RW_PUSH_INTERVAL = '5s'
}
if ($Stage2Cell -or $Stage3) {
    $environment.STAGE2 = if ($Stage2Cell) { 'true' } else { 'false' }
    $environment.DIRECT_AVAILABILITY = 'false'
    $environment.QUEUE_VUS = [string]$metadata.queueVus
}
if ($Stage3) { $environment.STAGE3 = 'true' }

function Save-RunDiagnostics {
    if (!$diagnostics) { return }
    try {
        $metadata.diagnostics = Stop-Stage3Diagnostics $diagnostics $metadata.launchedAt $metadata.loadStoppedAt
    } catch {
        $metadata.diagnostics = @{ covered = $false; errors = @($_.Exception.Message) }
    } finally {
        $script:diagnostics = $null
    }
    if (!$metadata.diagnostics.covered) { Write-Warning "Diagnostic coverage is incomplete. See $run/diagnostics." }
    Save-Metadata
}

try {
if ($traceEnabled) {
    . "$PSScriptRoot/stage3/Diagnostics.ps1"
    $diagnostics = Start-Stage3Diagnostics (Join-Path $run 'diagnostics') $stage2Compose -Packets:$TracePackets
}
if ($Stage2Burst) {
    $traceScreening = ($screeningFile | ConvertFrom-Json).queueA
    Invoke-Stage2Redis HSET $traceRegistry $traceScreening $RunId | Out-Null
    $traceRegistered = $true
    $holders = @(Initialize-Stage2Burst $traceScreening)
}
$delay = ($launchAt - [DateTimeOffset]::UtcNow).TotalMilliseconds
if ($delay -gt 0) { Start-Sleep -Milliseconds ([int]$delay) }
$metadata.launchedAt = [DateTimeOffset]::UtcNow.ToString('o')
$entry = Join-Path $PSScriptRoot 'k6/stage1.js'
$arguments = @('run', '--no-color', '--quiet', '--log-format=raw', '--log-output=file=audit.log',
    '--out=experimental-prometheus-rw', "`"$entry`"")
$load = Start-Process -FilePath $k6 -ArgumentList $arguments -WorkingDirectory $run -Environment $environment `
    -WindowStyle Hidden -PassThru -RedirectStandardOutput (Join-Path $run 'k6.stdout.log') `
    -RedirectStandardError (Join-Path $run 'k6.stderr.log')
$metadata.k6Pid = $load.Id
Save-Metadata
Write-Output "Run $RunId started, k6 PID $($load.Id). Evidence: $run"

$processIds = @($load.Id) + @((Get-Content -Raw -LiteralPath $apps | ConvertFrom-Json).pid)
$samples = Join-Path $run 'host-processes.jsonl'
function Save-ProcessSample {
    $processes = @(Get-Process -Id $processIds -ErrorAction SilentlyContinue | ForEach-Object {
        @{ pid = $_.Id; cpuSeconds = $_.CPU; workingSetBytes = $_.WorkingSet64; threads = $_.Threads.Count }
    })
    @{ utc = [DateTimeOffset]::UtcNow.ToString('o'); processes = $processes } | ConvertTo-Json -Depth 4 -Compress |
        Add-Content -LiteralPath $samples -Encoding utf8
}

function Collect-StoreEvidence([string] $name, [string] $phase, [string[]] $requirements = @()) {
    & $pwsh -NoProfile -File (Join-Path $PSScriptRoot 'evidence/Collect.ps1') -SeedPath $seed `
        -OutputPath (Join-Path $run "$name.json") -Phase $phase @collectArguments @requirements | Out-Host
    return $LASTEXITCODE
}

try {
    # Observe recovery on both sides of the refund window and at 40:00.
    $liveAt = switch ($Mode) {
        'main' { 120, 780, 1795, 1830, 2100, 2400, 3000 }
        'pilot' { ($WarmupSeconds + 60) }
        'smoke' { 20, 34 }
    }
    $clock = [Diagnostics.Stopwatch]::StartNew()
    if (($Stage2Cell -or $Stage3) -and $Mode -in 'pilot','main') {
        $auditFile = Join-Path $run 'audit.log'
        do {
            if ($load.HasExited -or $clock.Elapsed.TotalSeconds -gt 20) { throw 'Missing k6 queue scenario clock' }
            Start-Sleep -Milliseconds 100
            $marker = if (Test-Path -LiteralPath $auditFile) {
                Select-String -LiteralPath $auditFile -Pattern 'AUDIT (\{.*"type":"stage2_clock".*\})' |
                    Select-Object -First 1
            }
        } until ($marker)
        $queueStartMs = [long](($marker.Matches[0].Groups[1].Value | ConvertFrom-Json).queueStartMs)
        $metadata.queueStartMs = $queueStartMs
        if ($Mode -eq 'main') {
            $metadata.stableWindows = [ordered]@{
                low = @{ startMs = $queueStartMs + 600e3; endMs = $queueStartMs + 1500e3 }
                high = @{ startMs = $queueStartMs + 2400e3; endMs = $queueStartMs + 3300e3 }
            }
            $targets = @(foreach ($window in $metadata.stableWindows.GetEnumerator()) {
                @{ time = $window.Value.startMs; action = "$($window.Key)-start" }
                @{ time = $window.Value.endMs; action = "$($window.Key)-end" }
            })
        } else {
            $metadata.stableStartMs = $queueStartMs + 30e3
            $metadata.stableEndMs = $queueStartMs + 150e3
            $targets = @(@{ time = $metadata.stableStartMs; action = 'stable-start' },
                         @{ time = $metadata.stableEndMs; action = 'stable-end' })
            if ($Stage2Burst) {
                $metadata.burstTargetMs = $metadata.stableStartMs + 45e3
                $targets += @{ time = $metadata.burstTargetMs - 3e3; action = 'burst' }
            }
        }
        $targets += foreach ($time in $liveAt) {
            @{ time = $queueStartMs + $time * 1000L; action = 'live'; snapshot = "live-$time" }
        }
        Save-Metadata
        foreach ($target in ($targets | Sort-Object -Stable { $_.time })) {
            while (!$load.HasExited) {
                $remaining = $target.time - [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
                if ($remaining -le 0) { break }
                Save-ProcessSample
                Start-Sleep -Milliseconds ([int][Math]::Min(5000, $remaining))
            }
            if ($load.HasExited) { throw "k6 exited before $($target.action)" }
            switch ($target.action) {
                'live' {
                    if ((Collect-StoreEvidence $target.snapshot Live) -ne 0) {
                        $metadata.stoppedFor = $target.snapshot
                        throw "Live integrity check failed; see $($target.snapshot).json"
                    }
                }
                'burst' { Invoke-Stage2Burst $metadata.burstTargetMs $traceScreening $holders }
                default { Save-Stage2Snapshot $target.action $target.time }
            }
        }
        $liveAt = @()
    }
    foreach ($time in $liveAt) {
        while (!$load.HasExited -and $clock.Elapsed.TotalSeconds -lt $time) {
            Save-ProcessSample
            Start-Sleep -Milliseconds ([int][Math]::Min(5000, [Math]::Max(1, $time * 1000 - $clock.Elapsed.TotalMilliseconds)))
        }
        if ($load.HasExited) { break }
        $capture = "live-$time"
        if ((Collect-StoreEvidence $capture Live) -ne 0) {
            $metadata.stoppedFor = $capture
            throw "Live integrity check failed; see $capture.json"
        }
    }
    while (!$load.WaitForExit(5000)) { Save-ProcessSample }
    $metadata.k6Exit = $load.ExitCode
    if ($load.ExitCode -ne 0) { throw "k6 exited with code $($load.ExitCode); see $run" }
} finally {
    if (!$load.HasExited) {
        Stop-Process -Id $load.Id -ErrorAction SilentlyContinue
        $load.WaitForExit(10000) | Out-Null
    }
    $metadata.loadStoppedAt = [DateTimeOffset]::UtcNow.ToString('o')
    Save-RunDiagnostics
    if ($traceRegistered) {
        Save-Stage2Trace $traceScreening
        $traceRegistered = $false
    }
    $requirements = @('-RequireNormalPurchases')
    if ($Mode -eq 'smoke') { $requirements += '-RequireCompletedRefund' }
    $metadata.integrityExit = Collect-StoreEvidence 'settled' 'Settled' $requirements
    if (($Stage2Cell -or $Stage3) -and $metadata.stableEndMs) { Save-Stage2NginxErrors }
    Save-Metadata
}
if ($Stage3 -and $Mode -eq 'pilot') {
    node (Join-Path $PSScriptRoot 'stage2/Report.mjs') run $run | Out-Host
    if ($LASTEXITCODE -ne 0) { throw "Pilot assessment failed; see $run" }
    $assessment = Get-Content -LiteralPath (Join-Path $run 'assessment.json') -Raw | ConvertFrom-Json
    if ($metadata.integrityExit -eq 0 -and !$assessment.valid) { throw "Stage3 pilot did not pass; see $run/assessment.json" }
}
if ($metadata.integrityExit -ne 0) { throw "Settled integrity check failed; see $run" }
Write-Output "Run $RunId finished with a settled store."
} finally {
    Save-RunDiagnostics
    if ($traceRegistered) { Save-Stage2Trace $traceScreening }
}
