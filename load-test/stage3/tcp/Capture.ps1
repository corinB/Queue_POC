#Requires -Version 7.5

function Test-Stage3PacketFilters([string]$Inventory, [string[]]$Expected) {
    $inventoryNames = Get-Stage3PacketFilterNames $Inventory
    if ($null -eq $inventoryNames -or $inventoryNames.Count -ne $Expected.Count) { return $false }
    foreach ($name in $Expected) { if ($name -cnotin $inventoryNames) { return $false } }
    return $true
}

function Get-Stage3PacketFilterNames([string]$Inventory) {
    $names = [System.Collections.Generic.List[string]]::new()
    if ($Inventory -match '\A\s*(?:No packet filters specified\.?|패킷 필터를 지정하지 않았습니다\.?|(?:Packet filters|패킷 필터):\s+(?:None|없음))\s*\z') {
        return ,$names.ToArray()
    }
    if ($Inventory -notmatch '\A\s*(?:Packet filters|패킷 필터):') { return $null }
    foreach ($line in $Inventory -split '\r?\n') {
        if ($line -match '^\s*\d+\s+(\S+)(?:\s|$)') { $names.Add($Matches[1]); continue }
        if ($line -notmatch '^\s*(?:(?:Packet filters|패킷 필터):?\s*|#\s+.*|[-\s]*)$') { return $null }
    }
    if (!$names.Count) { return $null }
    return ,$names.ToArray()
}

function Assert-Stage3TraceAdministrator {
    if (!$IsWindows) { throw 'TCP packet capture requires Windows and Docker Desktop' }
    $principal = [Security.Principal.WindowsPrincipal]::new([Security.Principal.WindowsIdentity]::GetCurrent())
    if (!$principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
        throw 'TCP packet capture requires an elevated PowerShell. Reopen this shell as Administrator before starting the run.'
    }
}

function Invoke-Stage3TraceDocker([string[]]$Arguments) {
    $PSNativeCommandUseErrorActionPreference = $false
    $output = @(docker @Arguments 2>&1 | ForEach-Object { $_.ToString() })
    if ($LASTEXITCODE -ne 0) { throw "docker $($Arguments[0]) failed: $($output -join ' ')" }
    $output
}

function Get-Stage3DockerCaptureFilter {
    'ip and tcp and (port 8080 or port 18181 or port 18182 or port 18185 or port 18186) and (tcp[13] & 6 != 0)'
}

function Start-Stage3WindowsCapture([string]$Directory, [int]$TimeoutSeconds) {
    $info = [Diagnostics.ProcessStartInfo]::new((Get-Process -Id $PID).Path)
    $info.UseShellExecute = $false
    $info.CreateNoWindow = $true
    foreach ($argument in @('-NoProfile', '-File', (Join-Path $PSScriptRoot 'Windows-Capture.ps1'),
            '-Directory', $Directory, '-TimeoutSeconds', [string]$TimeoutSeconds)) {
        $info.ArgumentList.Add($argument)
    }
    [Diagnostics.Process]::Start($info)
}

function Wait-Stage3PacketTraceReady($Trace) {
    $clock = [Diagnostics.Stopwatch]::StartNew()
    while ($clock.Elapsed.TotalSeconds -lt 20) {
        if ($Trace.Windows.HasExited) { throw "Windows capture exited before readiness. See $($Trace.Directory)/windows/status.log" }
        $logs = Invoke-Stage3TraceDocker @('logs', '--tail', '20', $Trace.DockerId)
        $running = (Invoke-Stage3TraceDocker @('inspect', '--format', '{{.State.Running}}', $Trace.DockerId)) -join ''
        if ($running -cne 'true') { throw "Docker TCP capture exited before readiness: $($logs -join ' ')" }
        if ((Test-Path -LiteralPath (Join-Path $Trace.Directory 'windows/ready')) -and
                ($logs -match 'listening on')) {
            return
        }
        Start-Sleep -Milliseconds 200
    }
    throw "TCP capture readiness timed out. See $($Trace.Directory)"
}

function Start-Stage3PacketTrace {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Directory,
        [Parameter(Mandatory)][ValidatePattern('^[a-f0-9]{12,64}$')][string]$NginxContainer,
        [ValidateRange(30,7200)][int]$TimeoutSeconds = 300,
        [ValidateNotNullOrEmpty()][string]$Image = $(if ($env:TICKETING_STAGE3_PACKET_TRACE_IMAGE) {
            $env:TICKETING_STAGE3_PACKET_TRACE_IMAGE
        } else { 'ticketing-tcp-observer:local' })
    )
    Assert-Stage3TraceAdministrator
    if ($Image -notmatch '^[a-zA-Z0-9][a-zA-Z0-9_./:@-]+$') { throw 'Invalid local capture image name' }
    if (!(Test-Path -LiteralPath (Join-Path $env:windir 'System32/pktmon.exe'))) { throw 'pktmon.exe is unavailable' }
    try {
        $imageId = (Invoke-Stage3TraceDocker @('image', 'inspect', '--format', '{{.Id}}', $Image)) -join ''
    } catch { throw "Packet capture image $Image is unavailable locally. See stage3/tcp/README.md." }
    if ($imageId -cnotmatch '^sha256:[a-f0-9]{64}$') { throw 'Could not verify the local TCP capture image ID' }
    $target = (Invoke-Stage3TraceDocker @('inspect', '--format', '{{.Id}} {{.State.Running}}', $NginxContainer)) -join ''
    if ($target -cnotmatch '^([a-f0-9]{64}) true$' -or !$Matches[1].StartsWith($NginxContainer, [StringComparison]::Ordinal)) {
        throw 'The specified Nginx container ID must identify a running container'
    }
    $targetId = $Matches[1]
    $directoryPath = [IO.Path]::GetFullPath($Directory)
    if (Test-Path -LiteralPath $directoryPath) { throw "TCP capture directory already exists: $directoryPath" }
    [void](New-Item -ItemType Directory -Path $directoryPath)
    $token = [guid]::NewGuid().ToString('N')
    $trace = @{ Directory = $directoryPath; NginxId = $targetId; DockerId = $null; DockerName = "stage3-tcp-$token"
        Owner = $token; Windows = $null; StartedAt = [DateTimeOffset]::UtcNow.ToString('o'); ReadyAt = $null
        StopRequestedAt = $null; StoppedAt = $null; CleanupErrors = @(); TimeoutSeconds = $TimeoutSeconds
        ImageId = $imageId; Stopped = $false }
    try {
        # Linux cooked v2 (20 bytes), minimum IPv4 (20), and minimum TCP (20).
        $captureCommand = 'exec timeout -s INT -k 5 "$1" tcpdump -p -i any -y LINUX_SLL2 -s 60 -nn -S -tt -l "$2"'
        $arguments = @('run', '--detach', '--pull=never', '--name', $trace.DockerName,
            '--label', "io.ticketing.tcp-owner=$token", '--network', "container:$targetId", '--cap-drop', 'ALL',
            '--cap-add', 'NET_RAW', '--read-only', '--stop-signal', 'SIGINT', '--log-driver', 'json-file',
            '--log-opt', 'max-size=32m', '--log-opt', 'max-file=2', '--entrypoint', 'sh', $imageId,
            '-ec', $captureCommand, 'capture', [string]$TimeoutSeconds, (Get-Stage3DockerCaptureFilter))
        $helperId = (Invoke-Stage3TraceDocker $arguments) -join ''
        if ($helperId -cnotmatch '^[a-f0-9]{64}$') { throw 'Docker did not return the capture helper ID' }
        $trace.DockerId = $helperId
        $windows = (New-Item -ItemType Directory -Path (Join-Path $directoryPath 'windows')).FullName
        $trace.Windows = Start-Stage3WindowsCapture $windows $TimeoutSeconds
        Wait-Stage3PacketTraceReady $trace
        $trace.ReadyAt = [DateTimeOffset]::UtcNow.ToString('o')
        Write-Stage3PacketTraceStatus $trace
        return $trace
    } catch {
        $startFailure = $_
        try { Stop-Stage3PacketTrace $trace } catch { throw "TCP start failed: $startFailure. Cleanup also failed: $_" }
        throw $startFailure
    }
}

function Write-Stage3PacketTraceStatus($Trace) {
    [ordered]@{
        startedAt = $Trace.StartedAt; readyAt = $Trace.ReadyAt; stopRequestedAt = $Trace.StopRequestedAt; stoppedAt = $Trace.StoppedAt
        timeoutSeconds = $Trace.TimeoutSeconds; nginxContainerId = $Trace.NginxId; captureContainerId = $Trace.DockerId
        captureImageId = $Trace.ImageId; windowsPid = if ($Trace.Windows) { $Trace.Windows.Id }
        windowsPorts = @(18180,18181,18182,18185,18186); dockerFilter = Get-Stage3DockerCaptureFilter
        cleanupErrors = $Trace.CleanupErrors
    } | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $Trace.Directory 'status.json') -Encoding utf8
}

function Stop-Stage3PacketTrace($Trace) {
    if (!$Trace -or $Trace.Stopped) { return }
    $Trace.StopRequestedAt = [DateTimeOffset]::UtcNow.ToString('o')
    $errors = [System.Collections.Generic.List[string]]::new()
    if ($Trace.ReadyAt -and $Trace.Windows.HasExited) { $errors.Add('Windows capture ended before the requested stop; coverage is incomplete') }
    if ($Trace.Windows -and !$Trace.Windows.HasExited) {
        try { [IO.File]::WriteAllText((Join-Path $Trace.Directory 'windows/stop'), [DateTimeOffset]::UtcNow.ToString('o')) }
        catch { $errors.Add("Cannot signal the Windows trace helper: $_") }
    }
    $containerId = $Trace.DockerId
    if (!$containerId) {
        try {
            $owned = (Invoke-Stage3TraceDocker @('inspect', '--format', '{{.Id}} {{index .Config.Labels "io.ticketing.tcp-owner"}}', $Trace.DockerName)) -join ''
            if ($owned -cmatch '^([a-f0-9]{64}) ([a-f0-9]{32})$' -and $Matches[2] -ceq $Trace.Owner) { $containerId = $Matches[1] }
        } catch {
            if ($_ -notmatch 'No such (object|container)') { $errors.Add("Cannot check failed Docker startup for owned helper: $_") }
        }
    }
    if ($containerId) {
        $Trace.DockerId = $containerId
        if ($Trace.ReadyAt) {
            try {
                $running = (Invoke-Stage3TraceDocker @('inspect', '--format', '{{.State.Running}}', $containerId)) -join ''
                if ($running -cne 'true') { $errors.Add('Docker capture ended before the requested stop; coverage is incomplete') }
            } catch { $errors.Add("Cannot verify Docker TCP capture coverage $containerId`: $_") }
        }
        try { [void](Invoke-Stage3TraceDocker @('stop', '--time', '5', $containerId)) }
        catch { $errors.Add("Cannot stop Docker TCP capture $containerId`: $_") }
        try {
            $logs = @(Invoke-Stage3TraceDocker @('logs', '--timestamps', $containerId))
            $logs | Set-Content -LiteralPath (Join-Path $Trace.Directory 'docker-tcp.txt') -Encoding utf8
            if ($Trace.ReadyAt -and !($logs -match 'listening on')) {
                $errors.Add('Docker trace start record is missing from the exported logs; coverage may be truncated')
            }
        }
        catch { $errors.Add("Cannot export Docker TCP capture $containerId`: $_") }
        try { [void](Invoke-Stage3TraceDocker @('rm', '--force', $containerId)) }
        catch { $errors.Add("Cannot remove Docker TCP capture $containerId`: $_") }
    }
    if ($Trace.Windows) {
        if (!$Trace.Windows.WaitForExit(30000)) {
            $errors.Add("Windows capture PID $($Trace.Windows.Id) is still cleaning up; inspect windows/status.log. It was not killed because it owns pktmon.")
        } elseif ($Trace.Windows.ExitCode -ne 0) {
            $errors.Add("Windows capture exited $($Trace.Windows.ExitCode); inspect windows/status.log.")
        }
    }
    $Trace.Stopped = $true
    $Trace.StoppedAt = [DateTimeOffset]::UtcNow.ToString('o')
    $Trace.CleanupErrors = @($errors)
    Write-Stage3PacketTraceStatus $Trace
    if ($errors.Count) { throw ($errors -join ' ') }
}
