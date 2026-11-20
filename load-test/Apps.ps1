param(
    [Parameter(Mandatory)][ValidateSet('Start', 'Stop')][string] $Action,
    [string] $Java = $(if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java.exe' } else { 'java.exe' }),
    [string] $BindAddress = '127.0.0.1',
    [ValidateSet('A', 'B', 'C', 'D')][string] $Stage2Cell,
    [switch] $Stage2ReplyDrop,
    [switch] $Stage3,
    [string] $ProcessDirectory
)

$ErrorActionPreference = 'Stop'
if ($Stage3 -and ($Stage2Cell -or $Stage2ReplyDrop)) { throw 'Choose either Stage2 or Stage3.' }
if ($Stage2ReplyDrop -and $Stage2Cell -notin 'C','D') {
    throw 'Redis reply-loss verification requires the Stage2 entry window.'
}
$workRoot = if ($Stage3) { '.work/stage3' } elseif ($Stage2Cell) { '.work/stage2' } else { '.work' }
$work = if ($ProcessDirectory) { [IO.Path]::GetFullPath($ProcessDirectory) } else { Join-Path $PSScriptRoot "$workRoot/apps" }
$manifest = Join-Path $work 'processes.json'
$runtimeManifest = Join-Path $work 'runtime.json'
$services = @(
    @{ Name = 'fake-pg'; Module = 'fake-pg'; Port = 18184; Heap = '256m' },
    @{ Name = 'payments'; Module = 'payments'; Port = 18183; Heap = '512m' },
    @{ Name = 'ticket-availability-1'; Module = 'ticket-availability'; Port = 18181; Heap = '768m' },
    @{ Name = 'ticket-availability-2'; Module = 'ticket-availability'; Port = 18182; Heap = '768m' }
)
if ($Stage3) {
    $services = @(
        @{ Name = 'fake-pg'; Module = 'fake-pg'; Port = 18184; Heap = '256m'; InitialHeap = '128m'; DbPool = 0 },
        @{ Name = 'payments'; Module = 'payments'; Port = 18183; Heap = '512m'; InitialHeap = '128m'; DbPool = 10 },
        @{ Name = 'ticket-availability-1'; Module = 'ticket-availability'; Port = 18181; Heap = '512m'; InitialHeap = '64m'; DbPool = 10 },
        @{ Name = 'ticket-availability-2'; Module = 'ticket-availability'; Port = 18182; Heap = '512m'; InitialHeap = '64m'; DbPool = 10 },
        @{ Name = 'booking-1'; Module = 'booking'; Port = 18185; Heap = '256m'; InitialHeap = '64m'; DbPool = 0 },
        @{ Name = 'booking-2'; Module = 'booking'; Port = 18186; Heap = '256m'; InitialHeap = '64m'; DbPool = 0 }
    )
}

function Stop-ExperimentApps {
    if (!(Test-Path -LiteralPath $manifest)) { return }
    $records = @(Get-Content -Raw -LiteralPath $manifest | ConvertFrom-Json)
    foreach ($record in $records) {
        $process = Get-Process -Id $record.pid -ErrorAction SilentlyContinue
        if ($process -and $process.StartTime.ToUniversalTime().Ticks -eq [long]$record.startTicks) {
            Stop-Process -Id $process.Id
            $process.WaitForExit(10000) | Out-Null
            if (!$process.HasExited) { throw "Experiment process $($record.name) is still running" }
        }
    }
    Remove-Item -LiteralPath $manifest
    if ($Stage3 -and (Test-Path -LiteralPath $runtimeManifest)) {
        Remove-Item -LiteralPath $runtimeManifest
    }
}

if ($Action -eq 'Stop') {
    Stop-ExperimentApps
    return
}

if (Test-Path -LiteralPath $manifest) { throw 'Stop the previous experiment apps before starting again.' }
New-Item -Path $work -ItemType Directory -Force | Out-Null
$connection = @{
    TICKETING_DB_URL = 'jdbc:postgresql://127.0.0.1:15432/ticket_availability'
    PAYMENTS_DATASOURCE_URL = 'jdbc:postgresql://127.0.0.1:15432/payments'
    TICKETING_POSTGRES_PASSWORD = $env:TICKETING_LOAD_POSTGRES_PASSWORD ?? 'ticketing-load-local'
    TICKETING_REDIS_HOST = '127.0.0.1'
    TICKETING_REDIS_PORT = '16379'
    TICKETING_KAFKA_BOOTSTRAP_SERVERS = '127.0.0.1:19092'
    TICKETING_PAYMENTS_URL = 'http://127.0.0.1:18183'
    FAKE_PG_BASE_URL = 'http://127.0.0.1:18184'
}
if ($Stage3) {
    $connection.TICKETING_AVAILABILITY_URL = 'http://127.0.0.1:18181'
}
$records = @()
try {
    foreach ($service in $services) {
        $libs = Join-Path $PSScriptRoot "$workRoot/build/$($service.Module)/libs"
        $jars = @(Get-ChildItem -LiteralPath $libs -Filter '*.jar')
        if ($jars.Count -ne 1) { throw "Run Build.ps1 before starting $($service.Name)" }
        $jar = $jars[0].FullName
        $initialHeap = $service.InitialHeap ?? '128m'
        $arguments = @("-Xms$initialHeap", "-Xmx$($service.Heap)", '-jar', "`"$jar`"", "--server.address=$BindAddress",
            "--server.port=$($service.Port)")
        if (!$Stage3 -or $service.DbPool -gt 0) {
            $pool = $service.DbPool ?? 10
            $arguments += "--spring.datasource.hikari.maximum-pool-size=$pool"
        }
        $arguments += '--management.endpoints.web.exposure.include=health,prometheus',
            '--management.metrics.distribution.percentiles-histogram.http.server.requests=true'
        if ($Stage3) {
            switch ($service.Module) {
                'payments' { $arguments += '--payments.approval.mode=inline' }
                'ticket-availability' {
                    $arguments += '--ticketing.admission.mode=split', '--ticketing.checkout-release.notify-enabled=true',
                        '--ticketing.admission.checkout-capacity=10'
                }
                'booking' { $arguments += '--ticketing.admission.checkout-capacity=10' }
            }
        }
        if ($Stage2Cell -and $service.Module -eq 'ticket-availability') {
            $deduplicate = ($Stage2Cell -in 'B','D').ToString().ToLowerInvariant()
            $batch = ($Stage2Cell -in 'C','D').ToString().ToLowerInvariant()
            $arguments += "--ticketing.admission.deduplicate-rank-lookup=$deduplicate",
                "--ticketing.admission.batch-entry-window=$batch", '--ticketing.admission.observe-rank-lookups=true'
        }
        if ($Stage2ReplyDrop -and $service.Port -eq 18181) {
            $arguments += '--spring.data.redis.port=26380'
        }
        $javaProcess = Start-Process -FilePath $Java -ArgumentList $arguments -Environment $connection -WorkingDirectory $work `
            -WindowStyle Hidden -PassThru -RedirectStandardOutput (Join-Path $work "$($service.Name).stdout.log") `
            -RedirectStandardError (Join-Path $work "$($service.Name).stderr.log")
        $records += [pscustomobject]@{
            name = $service.Name; port = $service.Port; pid = $javaProcess.Id; bind = $BindAddress
            startTicks = [string]$javaProcess.StartTime.ToUniversalTime().Ticks; heap = $service.Heap
            jarSha256 = (Get-FileHash -Algorithm SHA256 -LiteralPath $jar).Hash
        }
        if ($Stage2Cell) { $records[-1] | Add-Member -NotePropertyName stage2Cell -NotePropertyValue $Stage2Cell }
        if ($Stage3) {
            $records[-1] | Add-Member -NotePropertyMembers @{
                stage = 3; initialHeap = $initialHeap; dbPoolSize = $service.DbPool
            }
        }
        if ($Stage2ReplyDrop -and $service.Port -eq 18181) {
            $records[-1] | Add-Member -NotePropertyName stage2ReplyDrop -NotePropertyValue $true
        }
        ConvertTo-Json -InputObject $records | Set-Content -LiteralPath $manifest -Encoding utf8

        $deadline = [DateTime]::UtcNow.AddSeconds(90)
        do {
            if ($javaProcess.HasExited) { throw "$($service.Name) exited. See logs in $work" }
            try { $health = Invoke-RestMethod "http://127.0.0.1:$($service.Port)/actuator/health" -TimeoutSec 3 }
            catch { $health = $null }
            if ($health.status -eq 'UP') { break }
            Start-Sleep -Seconds 1
        } while ([DateTime]::UtcNow -lt $deadline)
        if ($health.status -ne 'UP') { throw "Health check timed out for $($service.Name). See logs in $work" }
        $metrics = Invoke-WebRequest "http://127.0.0.1:$($service.Port)/actuator/prometheus" -TimeoutSec 5
        if ($metrics.Content -notmatch 'jvm_memory_used_bytes') { throw "Missing JVM metrics for $($service.Name)" }
        Write-Output "$($service.Name) UP on $($service.Port), PID $($javaProcess.Id)"
    }
    if ($Stage3) {
        [ordered]@{
            stage = 3; processCount = $records.Count; logicalProcessors = [Environment]::ProcessorCount
            heapInitialMiB = ($services | ForEach-Object { [int]$_.InitialHeap.TrimEnd('m') } | Measure-Object -Sum).Sum
            heapMaximumMiB = ($services | ForEach-Object { [int]$_.Heap.TrimEnd('m') } | Measure-Object -Sum).Sum
            dbConnectionLimit = ($services | ForEach-Object { $_.DbPool } | Measure-Object -Sum).Sum
            checkoutCapacity = 10; admissionMode = 'split'; approvalMode = 'inline'
            checkoutReleaseNotifyEnabled = $true; displayCacheEnabled = $false; screeningTimeCacheEnabled = $false
        } | ConvertTo-Json | Set-Content -LiteralPath $runtimeManifest -Encoding utf8
    }
} catch {
    Stop-ExperimentApps
    throw
}
