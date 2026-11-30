#Requires -Version 7.5
param([switch] $Trace)

$ErrorActionPreference = 'Stop'
$temp = [IO.Path]::GetFullPath([IO.Path]::GetTempPath()).TrimEnd('\','/')
$testRoot = Join-Path $temp ('ticketing-stage3-driver-' + [guid]::NewGuid().ToString('N'))
$source = Split-Path -Parent $PSScriptRoot
$runner = Join-Path $testRoot 'Run.ps1'
$fixture = New-Item -ItemType Directory -Path $testRoot
$previousTrace = $env:STAGE3_TRACE
$env:STAGE3_TRACE = 'true'
try {
    New-Item -ItemType Directory -Path "$testRoot/evidence", "$testRoot/stage2", "$testRoot/stage3", "$testRoot/.work/stage3/apps" | Out-Null
    Copy-Item -LiteralPath "$source/Run.ps1", "$source/levels.mjs" -Destination $testRoot
    Copy-Item -LiteralPath "$source/stage2/Report.mjs", "$source/stage2/analysis.mjs" -Destination "$testRoot/stage2"
    '[]' | Set-Content -LiteralPath "$testRoot/.work/stage3/apps/processes.json"
    @{
        stage=3; processCount=6; logicalProcessors=8; heapInitialMiB=512; heapMaximumMiB=2304
        dbConnectionLimit=30; checkoutCapacity=10; admissionMode='split'; approvalMode='inline'
        checkoutReleaseNotifyEnabled=$true; displayCacheEnabled=$false; screeningTimeCacheEnabled=$false
    } | ConvertTo-Json | Set-Content -LiteralPath "$testRoot/.work/stage3/apps/runtime.json"
    @'
param($OutputDirectory, $StartAt, [switch] $Stage3, $RunId)
if (!$Stage3 -or $RunId -ne 'stage3-pilot-test') { throw 'Wrong seed stage or run ID' }
'{}' | Set-Content -LiteralPath (Join-Path $OutputDirectory 'screenings.json')
'@ | Set-Content -LiteralPath "$testRoot/evidence/Seed.ps1"
    @'
param($SeedPath, $OutputPath, $Phase, [switch] $Stage3, $RunId, [switch] $RequireNormalPurchases)
if (!$Stage3 -or $RunId -ne 'stage3-pilot-test') { throw 'Wrong collector stage or run ID' }
@{passed=($Phase -eq 'Live')} | ConvertTo-Json | Set-Content -LiteralPath $OutputPath
if ($Phase -eq 'Settled') { exit 1 }
'@ | Set-Content -LiteralPath "$testRoot/evidence/Collect.ps1"
    @'
$stage2Compose = @('compose', '-p', 'ticketing-load-stage3')
function Get-Stage3NodeMetrics { @() }
function Save-Stage2NginxErrors { }
function Save-Stage2Snapshot($phase, $targetMs) {
    '{"nodes":[],"redis":[]}' | Set-Content -LiteralPath (Join-Path $run "metrics-$phase.json")
}
'@ | Set-Content -LiteralPath "$testRoot/stage2/Observe.ps1"
    @'
function Start-Stage3Diagnostics($Directory, $ComposeArguments, [switch] $Packets) {
    New-Item -ItemType Directory -Path $Directory | Out-Null
    'ready' | Set-Content -LiteralPath (Join-Path $Directory 'fixture-started')
    @{ directory=$Directory }
}
function Stop-Stage3Diagnostics($Diagnostics, $LaunchedAt, $LoadStoppedAt) {
    'closed' | Set-Content -LiteralPath (Join-Path $Diagnostics.directory 'fixture-finished')
    @{ covered=$true }
}
'@ | Set-Content -LiteralPath "$testRoot/stage3/Diagnostics.ps1"

    function Start-Sleep($Milliseconds) { }
    function Start-Process($FilePath, $ArgumentList, $WorkingDirectory, $Environment, $WindowStyle,
                           [switch] $PassThru, $RedirectStandardOutput, $RedirectStandardError) {
        if ($Environment.STAGE3 -ne 'true' -or $Environment.MODE -ne 'pilot' -or $Environment.QUEUE_VUS -ne '20') {
            throw 'Wrong Stage3 k6 settings'
        }
        if ($Environment.STAGE3_TRACE -ne ([bool]$Trace).ToString().ToLowerInvariant() -or
            (Test-Path -LiteralPath (Join-Path $WorkingDirectory 'diagnostics/fixture-started')) -ne [bool]$Trace) {
            throw 'Optional tracing must be ready before k6 and disabled by default'
        }
        $clock = [DateTimeOffset]::UtcNow.AddMinutes(-5).ToUnixTimeMilliseconds()
        ('AUDIT ' + (@{type='stage2_clock'; queueStartMs=$clock} | ConvertTo-Json -Compress)) |
            Set-Content -LiteralPath (Join-Path $WorkingDirectory 'audit.log')
        @{
            low=5000; planned=@{stable=@{queuePolls=120000}}
            metrics=@{
                'queue_poll_dispatched{phase:stable,scheduled_phase:stable}'=@{count=120000}
                'workload_http_responses{phase:stable}'=@{count=120000}
                'purchase_payment_submitted{phase:stable,journey:normal}'=@{count=360}
            }
        } | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath (Join-Path $WorkingDirectory 'summary.json')
        $load = [pscustomobject]@{ Id=999999999; ExitCode=0; HasExited=$false }
        $load | Add-Member ScriptMethod WaitForExit { $this.HasExited = $true; $true }
        return $load
    }

    $failure = try { & $runner -Stage3 -Mode pilot -QueueUsers 5000 -RunId stage3-pilot-test @PSBoundParameters }
        catch { $_.Exception.Message }
    if (($failure -join "`n") -notmatch 'Settled integrity check failed') { throw "Unexpected run result: $failure" }
    $runDirectory = Join-Path $testRoot '.work/stage3/runs/stage3-pilot-test'
    $assessment = Get-Content -LiteralPath (Join-Path $runDirectory 'assessment.json') -Raw | ConvertFrom-Json
    if (!$assessment.pilot.passed -or $assessment.settledPassed -or $assessment.valid) {
        throw 'A failed settlement must keep the pilot ineligible even if load criteria pass.'
    }
    if ($assessment.diagnosticsEnabled -ne [bool]$Trace) { throw 'The assessment must state whether tracing was enabled.' }
    $metadata = Get-Content -LiteralPath (Join-Path $runDirectory 'run.json') -Raw | ConvertFrom-Json
    if ($metadata.diagnosticsEnabled -ne [bool]$Trace -or
        (Test-Path -LiteralPath (Join-Path $runDirectory 'diagnostics/fixture-finished')) -ne [bool]$Trace) {
        throw 'The final metadata must record whether optional tracing was stopped'
    }
    'Stage3 pilot preserved valid load metrics and failed settlement in the assessment'
} finally {
    $env:STAGE3_TRACE = $previousTrace
    $resolved = (Resolve-Path -LiteralPath $fixture.FullName).Path
    if ($resolved -eq $testRoot -and (Split-Path -Parent $resolved) -eq $temp) {
        Remove-Item -LiteralPath $resolved -Recurse -Force
    }
}
