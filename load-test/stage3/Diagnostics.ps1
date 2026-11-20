function Get-Stage3DockerPipe {
    $endpoint = if ($env:DOCKER_HOST -and !$env:DOCKER_CONTEXT) { $env:DOCKER_HOST } else {
        docker context inspect --format '{{.Endpoints.docker.Host}}'
        if ($LASTEXITCODE -ne 0) { throw 'Cannot inspect the Docker endpoint for this diagnostic run.' }
    }
    if (@($endpoint).Count -ne 1 -or $endpoint -cnotmatch '^npipe:/+\./pipe/([\w.-]+)$') {
        throw 'Nginx tracing requires a local Docker named pipe.'
    }
    return '\\.\pipe\' + $Matches[1]
}

function Read-Stage3TraceStatus([string] $Path) {
    if (Test-Path -LiteralPath $Path) {
        try { Get-Content -LiteralPath $Path -Raw | ConvertFrom-Json -AsHashtable -DateKind Offset }
        catch { return $null }
    }
}

function Start-Stage3Diagnostics([string] $Directory, [string[]] $ComposeArguments, [switch] $Packets) {
    $nginx = @(docker @ComposeArguments ps -q nginx)
    if ($LASTEXITCODE -ne 0 -or $nginx.Count -ne 1 -or $nginx[0] -cnotmatch '^[0-9a-f]{12,64}$') {
        throw 'The Stage3 Nginx container must be running before starting diagnostics.'
    }
    $pipe = Get-Stage3DockerPipe
    $node = (Get-Command node -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source
    [void](New-Item -ItemType Directory -Path $Directory)
    $log = Join-Path $Directory 'nginx-stderr.log'
    $context = @{
        Directory = $Directory; Container = $nginx[0]; StopFile = Join-Path $Directory 'stop-nginx'
        CoveragePath = "$log.coverage.json"; PacketRequested = [bool]$Packets
        NginxProcess = $null; PacketCapture = $null
    }
    try {
        if ($Packets) {
            . "$PSScriptRoot/tcp/Capture.ps1"
            $context.PacketCapture = Start-Stage3PacketTrace -Directory (Join-Path $Directory 'packets') `
                -NginxContainer $context.Container -TimeoutSeconds 300
        }
        $scriptPath = Join-Path $PSScriptRoot 'NginxStderr.mjs'
        $arguments = @($scriptPath, $pipe, $context.Container, $log, $context.StopFile) | ForEach-Object { '"' + $_ + '"' }
        $context.NginxProcess = Start-Process -FilePath $node -ArgumentList $arguments -WorkingDirectory $Directory `
            -WindowStyle Hidden -PassThru -RedirectStandardOutput (Join-Path $Directory 'collector.stdout.log') `
            -RedirectStandardError (Join-Path $Directory 'collector.stderr.log')
        $deadline = [DateTimeOffset]::UtcNow.AddSeconds(15)
        do {
            $coverage = Read-Stage3TraceStatus $context.CoveragePath
            if ($context.NginxProcess.HasExited -or $coverage.error) {
                throw "Nginx logging could not start. See $Directory."
            }
            if ($coverage.openedAt -and !$coverage.closedAt) { return $context }
            Start-Sleep -Milliseconds 100
        } while ([DateTimeOffset]::UtcNow -lt $deadline)
        throw "Nginx logging did not become ready. See $Directory."
    } catch {
        $failure = $_
        $result = Stop-Stage3Diagnostics $context $null $null
        foreach ($message in $result.errors) { Write-Warning $message }
        throw $failure
    }
}

function Stop-Stage3Diagnostics($Diagnostics, $LaunchedAt, $LoadStoppedAt) {
    $errors = [Collections.Generic.List[string]]::new()
    $nginx = $Diagnostics.NginxProcess
    if ($nginx) {
        try {
            [void](New-Item -ItemType File -Path $Diagnostics.StopFile -Force)
            if (!$nginx.WaitForExit(5000)) {
                Stop-Process -InputObject $nginx
                $errors.Add('Nginx logging did not stop gracefully.')
            } elseif ($nginx.ExitCode -ne 0) {
                $errors.Add("Nginx logging exited with status $($nginx.ExitCode).")
            }
        } catch { $errors.Add($_.Exception.Message) }
    }
    $packetResult = $null
    if ($Diagnostics.PacketCapture) {
        try {
            . "$PSScriptRoot/tcp/Capture.ps1"
            Stop-Stage3PacketTrace $Diagnostics.PacketCapture
        } catch { $errors.Add($_.Exception.Message) }
        $packetResult = Read-Stage3TraceStatus (Join-Path $Diagnostics.Directory 'packets/status.json')
    }
    $coverage = Read-Stage3TraceStatus $Diagnostics.CoveragePath
    $nginxCovered = $LaunchedAt -and $LoadStoppedAt -and $coverage.openedAt -and $coverage.closedAt -and
        !$coverage.error -and $coverage.stoppedBy -eq 'sentinel' -and
        $coverage.openedAt -le [DateTimeOffset]$LaunchedAt -and $coverage.closedAt -ge [DateTimeOffset]$LoadStoppedAt
    if ($nginx -and $LaunchedAt -and !$nginxCovered) { $errors.Add('Nginx log coverage does not include the full workload.') }
    $packetWindowCovered = $null
    if ($Diagnostics.PacketRequested) {
        $packetWindowCovered = $LaunchedAt -and $LoadStoppedAt -and $packetResult.readyAt -and $packetResult.stopRequestedAt -and
            !$packetResult.cleanupErrors -and $packetResult.readyAt -le [DateTimeOffset]$LaunchedAt -and
            $packetResult.stopRequestedAt -ge [DateTimeOffset]$LoadStoppedAt
        if ($LaunchedAt -and !$packetWindowCovered) { $errors.Add('The packet capture window does not cover the full workload.') }
    }
    return [ordered]@{
        covered = $nginxCovered -and ($errors.Count -eq 0); nginxCovered = $nginxCovered
        nginxContainer = $Diagnostics.Container; nginx = $coverage
        packetCaptureRequested = $Diagnostics.PacketRequested; packetWindowCovered = $packetWindowCovered; packets = $packetResult
        errors = @($errors)
    }
}
