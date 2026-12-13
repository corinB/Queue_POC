#Requires -Version 7.5
[CmdletBinding()]
param(
    [ValidatePattern('^[a-z0-9][a-z0-9-]{0,35}$')][string] $RunPrefix = "refund-periodic-$([DateTime]::UtcNow.ToString('yyyyMMddHHmmss'))",
    [string] $Java = $(if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java.exe' } else { 'java.exe' }),
    [switch] $Smoke,
    [ValidateSet(1, 2)][int[]] $Stages = @(1, 2)
)

$ErrorActionPreference = 'Stop'
$loadRoot = Split-Path $PSScriptRoot -Parent
$workRoot = Join-Path $loadRoot '.work/periodic'
$apps = Join-Path $loadRoot 'Apps.ps1'
$history = @{
    1 = '.work/runs/stage1-restart-20261209T170312Z-main/apps.json'
    2 = '.work/stage2/runs/stage2-d-main-01/apps.json'
}
if ($Smoke) { $Stages = @(2) }
if (@($Stages | Select-Object -Unique).Count -ne $Stages.Count) { throw 'Specify each experiment stage only once' }
New-Item -ItemType Directory -Force -Path $workRoot | Out-Null
$lock = [IO.File]::Open((Join-Path $workRoot 'experiment.lock'), 'OpenOrCreate', 'ReadWrite', 'None')
$oldProject = $env:TICKETING_LOAD_COMPOSE_PROJECT
$completed = [Collections.Generic.List[string]]::new()
$failures = [Collections.Generic.List[string]]::new()
try {
    foreach ($stage in $Stages) {
        $buildRoot = if ($stage -eq 1) { '.work/build' } else { '.work/stage2/build' }
        $archives = Get-Content -Raw -LiteralPath (Join-Path $loadRoot $history[$stage]) | ConvertFrom-Json
        foreach ($record in $archives) {
            $module = $record.name -replace '^ticket-availability-[12]$', 'ticket-availability'
            $jar = @(Get-ChildItem -Path (Join-Path $loadRoot "$buildRoot/$module/libs/*.jar"))
            if ($jar.Count -ne 1 -or (Get-FileHash -LiteralPath $jar[0].FullName).Hash -ne $record.jarSha256) {
                throw "Stage $stage $module archived executable differs from its 60-minute run"
            }
        }
    }
    foreach ($stage in $Stages) {
        $runId = "$RunPrefix-s$stage"
        $project = "ticketing-$runId"
        $environmentDirectory = Join-Path $workRoot "environments/$runId"
        if (Test-Path -LiteralPath $environmentDirectory) { throw "Environment already exists for $runId" }
        $ports = 15432,16379,19092,18180,18181,18182,18183,18184
        $active = @([Net.NetworkInformation.IPGlobalProperties]::GetIPGlobalProperties().GetActiveTcpListeners() |
            Where-Object { $_.Port -in $ports })
        if ($active) { throw "Experiment ports are occupied: $($active.Port -join ', ')" }
        $compose = @('compose', '-p', $project, '-f', (Join-Path $loadRoot 'compose.yaml'))
        $volumes = @(docker volume ls --filter "label=com.docker.compose.project=$project" --format '{{.Name}}')
        if ($LASTEXITCODE -ne 0 -or $volumes) { throw "A fresh volume set is required for $project" }
        New-Item -ItemType Directory -Path $environmentDirectory | Out-Null
        $processDirectory = Join-Path $environmentDirectory 'apps'
        $location = Join-Path $workRoot "runs/$runId"
        $env:TICKETING_LOAD_COMPOSE_PROJECT = $project
        $appParameters = @{ Java = $Java; ProcessDirectory = $processDirectory }
        if ($stage -eq 2) { $appParameters.Stage2Cell = 'D' }
        try {
            docker @compose up -d --wait postgres redis kafka nginx
            if ($LASTEXITCODE -ne 0) { throw "Could not start $project" }
            $redisKeys = docker @compose exec -T redis redis-cli DBSIZE
            if ($LASTEXITCODE -ne 0 -or $redisKeys -ne '0') { throw "Redis did not start empty for $project" }
            $images = docker @compose images --format json
            if ($LASTEXITCODE -ne 0) { throw "Could not identify images for $project" }
            [ordered]@{ project = $project; stage = $stage; initialRedisKeys = 0; smoke = [bool]$Smoke
                images = $images | ConvertFrom-Json; checkedAt = [DateTimeOffset]::UtcNow.ToString('o') } |
                ConvertTo-Json -Depth 7 | Set-Content -LiteralPath (Join-Path $environmentDirectory 'environment.json') -Encoding utf8
            & $apps -Action Start @appParameters
            try {
                & (Join-Path $PSScriptRoot 'Run.ps1') -Stage $stage -RunId $runId -ProcessDirectory $processDirectory -Smoke:$Smoke
            } catch {
                $failures.Add("${runId}: $($_.Exception.Message)")
                Write-Warning $_.Exception.Message
            }
            if (Test-Path -LiteralPath (Join-Path $location 'summary.json')) { $completed.Add($location) }
        } finally {
            try { & $apps -Action Stop @appParameters }
            finally {
                docker @compose stop nginx postgres redis kafka
                if ($LASTEXITCODE -ne 0) { throw "Could not stop $project" }
            }
        }
    }
    if ($completed.Count -gt 0) {
        $report = node (Join-Path $PSScriptRoot 'Report.mjs') @completed
        if ($LASTEXITCODE -ne 0) { throw 'Periodic experiment reporting failed' }
        $reportPath = Join-Path $workRoot "$RunPrefix-report.json"
        $report | Set-Content -LiteralPath $reportPath -Encoding utf8
        Write-Output "Periodic experiment report: $reportPath"
    }
    if ($failures.Count) { throw ($failures -join [Environment]::NewLine) }
} finally {
    $env:TICKETING_LOAD_COMPOSE_PROJECT = $oldProject
    $lock.Dispose()
}
