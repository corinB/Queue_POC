#Requires -Version 7.5
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/Capture.ps1"

$inventory = @'
Packet filters:
  # Name Protocol Port
  - ---- -------- ----
  1 poc-a-18180-SYN TCP (SYN) 18180
  2 poc-a-18180-RST TCP (RST) 18180
'@
$owned = @('poc-a-18180-SYN','poc-a-18180-RST')
if (!(Test-Stage3PacketFilters $inventory $owned)) { throw 'Recognized ownership was rejected' }
if (Test-Stage3PacketFilters "$inventory`n  3 unrelated TCP 9092" $owned) { throw 'Foreign filter accepted as owned' }
if (Test-Stage3PacketFilters 'Unrecognized output' @()) { throw 'Unknown inventory was treated as empty' }
if (!(Test-Stage3PacketFilters "패킷 필터:`n    없음" @())) { throw 'Korean empty inventory was rejected' }
if ((Get-Stage3DockerCaptureFilter) -cne 'ip and tcp and (port 8080 or port 18181 or port 18182 or port 18185 or port 18186) and (tcp[13] & 6 != 0)') {
    throw 'Unexpected Docker TCP capture scope'
}

$parent = Join-Path ([IO.Path]::GetTempPath()) "ticketing-packet-scope-$PID"
[void](New-Item -ItemType Directory $parent)
$target = 'a' * 64
$helper = 'b' * 64
$calls = [System.Collections.Generic.List[string[]]]::new()
$readyFails = [ref]$false
$dockerRunning = [ref]'true'
function Assert-Stage3TraceAdministrator {}
function Invoke-Stage3TraceDocker([string[]]$Arguments) {
    $calls.Add($Arguments)
    switch ($Arguments[0]) {
        'image' { 'sha256:' + ('c' * 64) }
        'inspect' { if ($Arguments[2] -ceq '{{.State.Running}}') { $dockerRunning.Value } else { "$target true" } }
        'run' { $helper }
        'logs' { 'tcpdump: listening on any'; 'test tcpdump records' }
    }
}
function Start-Stage3WindowsCapture($Directory, $TimeoutSeconds) {
    $process = [pscustomobject]@{ Id = 1234; HasExited = $false; ExitCode = 0 }
    Add-Member -InputObject $process -MemberType ScriptMethod -Name WaitForExit -Value { $true }
    $process
}
function Wait-Stage3PacketTraceReady($Trace) {
    if (!$Trace.Windows -or $Trace.DockerId -cne $helper) { throw 'Expected both capture resources before readiness check' }
    if ($readyFails.Value) { throw 'test Windows capture failed readiness' }
}

try {
    $trace = Start-Stage3PacketTrace -Directory (Join-Path $parent 'success') -NginxContainer $target.Substring(0,12)
    if (!$trace.ReadyAt -or $trace.NginxId -cne $target) { throw 'Missing readiness or canonical target' }
    $dockerRun = @($calls.Where({ $_[0] -eq 'run' }))[0]
    if ('--pull=never' -notin $dockerRun -or "container:$target" -notin $dockerRun -or 'NET_RAW' -notin $dockerRun -or
            '--privileged' -in $dockerRun -or 'apk' -in ($dockerRun -join ' ')) { throw 'Unexpected Docker capture privileges or startup' }
    Stop-Stage3PacketTrace $trace
    $summary = Get-Content -Raw (Join-Path $trace.Directory 'status.json') | ConvertFrom-Json -AsHashtable
    if (!$summary.stopRequestedAt -or !$summary.stoppedAt -or $summary.cleanupErrors.Count -or !(Test-Path (Join-Path $trace.Directory 'windows/stop'))) {
        throw 'Successful stop did not write the expected evidence'
    }
    $calls.Clear()
    $readyFails.Value = $true
    try {
        Start-Stage3PacketTrace -Directory (Join-Path $parent 'rollback') -NginxContainer $target
        throw 'A failed capture start was accepted'
    } catch {
        if ($_ -notmatch 'test Windows capture failed readiness') { throw }
    }
    $cleanup = @($calls.Where({ $_[0] -in 'stop','rm' }))
    if ($cleanup.Count -ne 2 -or @($cleanup.Where({ $_[-1] -cne $helper })).Count) { throw 'Rollback did not limit cleanup to its capture helper' }
    if (!(Test-Path (Join-Path $parent 'rollback/windows/stop'))) { throw 'Rollback did not stop the owned Windows helper' }

    $readyFails.Value = $false
    $trace = Start-Stage3PacketTrace -Directory (Join-Path $parent 'coverage') -NginxContainer $target
    $trace.Windows.HasExited = $true
    $dockerRunning.Value = 'false'
    try {
        Stop-Stage3PacketTrace $trace
        throw 'Early capture exit did not fail coverage'
    } catch {
        if ($_ -notmatch 'coverage is incomplete') { throw }
    }
    $coverage = Get-Content -Raw (Join-Path $trace.Directory 'status.json') | ConvertFrom-Json -AsHashtable
    if (!$coverage.stopRequestedAt -or $coverage.cleanupErrors.Count -ne 2) { throw 'Expected both early exits in coverage evidence' }
} finally {
    foreach ($name in 'success','rollback','coverage') {
        $directory = Join-Path $parent $name
        if (!(Test-Path -LiteralPath $directory)) { continue }
        foreach ($relative in 'status.json','docker-tcp.txt','windows/stop','windows') {
            $path = Join-Path $directory $relative
            if (Test-Path -LiteralPath $path) { Remove-Item -LiteralPath $path }
        }
        Remove-Item -LiteralPath $directory
    }
    Remove-Item -LiteralPath $parent
}
'Stage3 packet scope, readiness, rollback and coverage checks passed'
