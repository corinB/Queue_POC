#Requires -Version 7.5
[CmdletBinding()]
param(
    [ValidateSet('Check', 'Pilot', 'Burst', 'All')][string] $Action = 'All',
    [ValidatePattern('^[a-zA-Z0-9_-]{1,45}$')][string] $RunPrefix = "stage2-$([DateTime]::UtcNow.ToString('yyyyMMddTHHmmssZ'))",
    [string] $Java = $(if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java.exe' } else { 'java.exe' }),
    [string] $BindAddress = '127.0.0.1',
    [switch] $PlanOnly,
    [switch] $Resume,
    [switch] $RetryInfrastructure
)

$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$report = Join-Path $PSScriptRoot 'Report.mjs'
$work = Join-Path $root '.work/stage2'
$plan = @()
if ($Action -in 'Check','All') {
    $plan += [pscustomobject]@{ cell = 'C'; users = 50; repeat = 0; burst = $true; check = $true }
}
if ($Action -in 'Pilot','All') {
    $pilot = node $report plan
    if ($LASTEXITCODE -ne 0) { throw 'Could not generate Stage2 matrix' }
    $plan += $pilot | ConvertFrom-Json
}
if ($Action -in 'Burst','All') {
    $plan += foreach ($cell in 'A','B','C','D') {
        [pscustomobject]@{ cell = $cell; users = 5000; repeat = 1; burst = $true }
    }
}
$manifest = foreach ($item in $plan) {
    $type = if ($item.check) { 'check' } elseif ($item.burst) { 'burst' } else { 'pilot' }
    $runId = "$RunPrefix-$type-$($item.cell.ToLowerInvariant())-$($item.users)-$($item.repeat)"
    [ordered]@{ runId = $runId; type = $type; directory = (Join-Path $work "runs/$runId"); cell = $item.cell
        users = $item.users; repeat = $item.repeat; burst = [bool]$item.burst; status = 'planned' }
}
if ($PlanOnly) { return $manifest | ConvertTo-Json -Depth 5 }

New-Item -ItemType Directory -Path $work -Force | Out-Null
$matrixLock = [IO.File]::Open((Join-Path $work 'matrix.lock'), 'OpenOrCreate', 'ReadWrite', 'None')
$apps = Join-Path $root 'Apps.ps1'
$active = $null
try {
$matrixDir = Join-Path $work "matrices/$RunPrefix"
$manifestPath = Join-Path $matrixDir 'manifest.json'
if ($RetryInfrastructure -and !$Resume) { throw 'RetryInfrastructure requires Resume.' }
if ($Resume) {
    if (!(Test-Path -LiteralPath $manifestPath)) { throw "Matrix manifest is missing: $manifestPath" }
    $manifest = @(Get-Content -LiteralPath $manifestPath -Raw | ConvertFrom-Json -AsHashtable)
} elseif (Test-Path -LiteralPath $matrixDir) {
    throw "Matrix prefix already exists: $RunPrefix. Use Resume to continue."
}
if (Test-Path -LiteralPath (Join-Path $work 'apps/processes.json')) { throw 'Stop the existing Stage2 apps before running the matrix.' }
if (Test-Path -LiteralPath (Join-Path $root '.work/apps/processes.json')) { throw 'Stop the existing Stage1 apps before running the matrix.' }
if (!$Resume) { New-Item -ItemType Directory -Path $matrixDir | Out-Null }
$reportPath = Join-Path $matrixDir 'report.json'

function Save-Matrix {
    ConvertTo-Json -InputObject @($manifest) -Depth 8 | Set-Content -LiteralPath $manifestPath -Encoding utf8
    node $report matrix $manifestPath | Set-Content -LiteralPath $reportPath -Encoding utf8
    if ($LASTEXITCODE -ne 0) { throw 'Stage2 report generation failed' }
}

Save-Matrix
    foreach ($item in $manifest) {
        if ($item.status -in 'passed','criteria-missed','integrity-failed') { continue }
        if ($item.status -in 'failed','running') {
            $previousRunPath = Join-Path $item.directory 'run.json'
            $previousRun = if (Test-Path -LiteralPath $previousRunPath) {
                Get-Content -LiteralPath $previousRunPath -Raw | ConvertFrom-Json
            }
            if ($previousRun.stoppedFor -or ($null -ne $previousRun.integrityExit -and $previousRun.integrityExit -ne 0)) {
                $item.status = 'integrity-failed'
                Save-Matrix
                continue
            }
            if (!$RetryInfrastructure) { throw "Previous attempt $($item.runId) did not complete. Inspect it before using RetryInfrastructure." }
            $item.attempts = @($item.attempts | Where-Object { $_ }) + @([ordered]@{
                runId = $item.runId; directory = $item.directory; status = $item.status; error = $item.error
            })
            $item.runId = $item.attempts[0].runId + '-r' + $item.attempts.Count
            $item.directory = Join-Path $work "runs/$($item.runId)"
            $item.Remove('error')
        }
        if ($active -ne $item.cell) {
            if ($active) { & $apps -Action Stop -Stage2Cell $active }
            $active = $item.cell
            & $apps -Action Start -Stage2Cell $active -Java $Java -BindAddress $BindAddress
        }
        $item.status = 'running'
        Save-Matrix
        try {
            $runArgs = @{ Mode = 'pilot'; RunId = $item.runId; QueueUsers = $item.users; Stage2Cell = $active
                Stage2Burst = $item.burst }
            & (Join-Path $root 'Run.ps1') @runArgs
            $assessment = node $report run $item.directory
            if ($LASTEXITCODE -ne 0) { throw 'Stage2 assessment failed' }
            $finding = $assessment | ConvertFrom-Json
            $item.status = if ($finding.valid) { 'passed' } else { 'criteria-missed' }
            if (!$finding.settledPassed -or ($finding.burst -and !$finding.burst.integrityPassed)) {
                $item.status = 'integrity-failed'
            }
            if ($item.type -eq 'check') {
                # The small run exercises the fixture and trace, regardless of full-load qualification.
                if (!$finding.burst.integrityPassed -or $null -eq $finding.burst.tenthAdmissionMs) {
                    throw 'Small Stage2 burst did not demonstrate ten returns and ten new admissions'
                }
                $item.status = 'passed'
            }
        } catch {
            if ($item.status -ne 'integrity-failed') { $item.status = 'failed' }
            $item.error = $_.Exception.Message
            throw
        } finally {
            if (Test-Path -LiteralPath $item.directory) {
                $appLogs = Join-Path $item.directory 'app-logs'
                New-Item -ItemType Directory -Path $appLogs | Out-Null
                Get-ChildItem -LiteralPath (Join-Path $work 'apps') -Filter '*.log' |
                    Copy-Item -Destination $appLogs
            }
            Save-Matrix
        }
    }
} finally {
    try {
        if ($active) { & $apps -Action Stop -Stage2Cell $active }
    } finally {
        $matrixLock.Dispose()
    }
}
Write-Output "Matrix: $reportPath"
