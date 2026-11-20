function Save-RunnerJson([string] $Path, $Value) {
    $temporary = "$Path.tmp"
    [IO.File]::WriteAllText($temporary, (ConvertTo-Json -InputObject $Value -Depth 20))
    [IO.File]::Move($temporary, $Path, $true)
}

function Save-RunMetadata {
    Save-RunnerJson (Join-Path $run 'run.json') $metadata
}

function Start-KubeClient([string[]] $Arguments, [string] $Stdout, [string] $Stderr) {
    Start-Process -FilePath $kubectl -ArgumentList $Arguments -Environment @{ KUBECONFIG = $Kubeconfig } `
        -WindowStyle Hidden -PassThru -RedirectStandardOutput $Stdout -RedirectStandardError $Stderr
}

function Start-KubePortForward([string] $TargetNamespace, [string] $Service, [int] $Port, [int] $TargetPort) {
    $out = Join-Path $run "forward-$Service.log"
    $errorLog = Join-Path $run "forward-$Service.stderr.log"
    $process = Start-KubeClient @('--namespace', $TargetNamespace, 'port-forward', '--address', '127.0.0.1',
        "svc/$Service", "${Port}:$TargetPort") $out $errorLog
    try {
        $deadline = [DateTimeOffset]::UtcNow.AddSeconds(15)
        do {
            if ($process.HasExited) { break }
            if (Select-String -LiteralPath $out -Pattern "^Forwarding from 127\.0\.0\.1:${Port} -> " -Quiet) {
                return $process
            }
            Start-Sleep -Milliseconds 100
        } while ([DateTimeOffset]::UtcNow -lt $deadline)
        throw "Could not forward $TargetNamespace/$Service at port $Port. See $errorLog."
    } catch {
        if (!$process.HasExited) { Stop-Process -InputObject $process -ErrorAction SilentlyContinue }
        throw
    }
}

function Wait-Until([long] $TargetMs) {
    while (($remaining = $TargetMs - [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()) -gt 0) {
        if ($monitorEndurance -and $remaining -gt 1000) {
            if ($logFollower.HasExited -or (Get-Content -LiteralPath $auditStream -Tail 16) -match '^K6_EXIT ') {
                throw "The endurance workload stopped before drain. See $auditStream."
            }
        }
        Start-Sleep -Milliseconds ([int][Math]::Min($(if ($monitorEndurance) { 5000 } else { 1000 }), $remaining))
    }
}

function Wait-ForPodLog([string] $Pattern, [int] $TimeoutSeconds) {
    $deadline = [DateTimeOffset]::UtcNow.AddSeconds($TimeoutSeconds)
    do {
        $match = Select-String -LiteralPath $auditStream -Pattern $Pattern | Select-Object -First 1
        if ($match) { return $match }
        if ($logFollower.HasExited) { throw "Workload log stream ended early. See $auditStream." }
        Start-Sleep -Milliseconds 250
    } while ([DateTimeOffset]::UtcNow -lt $deadline)
    throw "Workload log marker was not received. See $auditStream."
}

function Save-WorkloadAudit {
    $auditPath = Join-Path $run 'audit.log'
    if (Test-Path -LiteralPath $auditPath) { return }
    if ($Mode -eq 'endurance') {
        if (!(Test-Path -LiteralPath $auditStream)) { return }
        $file = [IO.FileStream]::new($auditStream, [IO.FileMode]::Open, [IO.FileAccess]::Read, [IO.FileShare]::ReadWrite)
        $reader = [IO.StreamReader]::new($file)
        $writer = [IO.StreamWriter]::new("$auditPath.tmp", $false)
        try {
            while ($null -ne ($line = $reader.ReadLine())) {
                if ($line.StartsWith('AUDIT ', [StringComparison]::Ordinal)) { $writer.WriteLine($line) }
            }
        } finally { $writer.Dispose(); $reader.Dispose() }
        [IO.File]::Move("$auditPath.tmp", $auditPath)
        return
    }
    $podLog = @(& $kubectl @kubeArgs logs "pod/$pod")
    if ($LASTEXITCODE -ne 0) { throw "Cannot read retained logs for workload Pod $pod." }
    [IO.File]::WriteAllLines((Join-Path $run 'k6-pod.log'), [string[]]$podLog)
    $auditRecords = @($podLog | Where-Object { $_.StartsWith('AUDIT ', [StringComparison]::Ordinal) })
    [IO.File]::WriteAllLines($auditPath, [string[]]$auditRecords)
}

function Read-Store([string] $Phase, [string] $File, [switch] $Preparation) {
    $requirements = @{ RequireNormalPurchases = $Phase -eq 'Settled' -and !$Preparation
        RequireCompletedRefund = $Phase -eq 'Settled' -and !$Preparation -and $Mode -in 'smoke', 'endurance' }
    $outputPath = Join-Path $run "$File.json"
    & (Join-Path $driver 'evidence/Collect.ps1') -Stage3 -RunId $RunId -SeedPath $seed `
        -OutputPath $outputPath -Phase $Phase -OpsBase $operationsBase @requirements | Out-Host
    $evidence = Get-Content -LiteralPath $outputPath -Raw | ConvertFrom-Json -AsHashtable
    return [int]($evidence.passed -ne $true)
}

function Save-CounterSnapshot([string] $Phase, [long] $TargetMs) {
    $snapshot = [ordered]@{ targetMs = $TargetMs; startedAt = [DateTimeOffset]::UtcNow.ToString('o') }
    $issues = [Collections.Generic.List[string]]::new()
    $snapshot.redisRequestedAt = [DateTimeOffset]::UtcNow.ToString('o')
    $snapshot.redis = @(& $kubectl @kubeArgs exec deploy/redis -- redis-cli --raw INFO commandstats |
        Where-Object { $_ -match '^cmdstat_(zrank|eval|evalsha):' })
    if ($LASTEXITCODE -ne 0) { $issues.Add('Redis commandstats could not be read.') }
    $snapshot.redisReceivedAt = [DateTimeOffset]::UtcNow.ToString('o')
    $snapshot.bookingMetricsRequestedAt = [DateTimeOffset]::UtcNow.ToString('o')
    $evaluationSeconds = ($TargetMs / 1000.0).ToString([Globalization.CultureInfo]::InvariantCulture)
    $nodes = [ordered]@{}
    try {
        foreach ($name in 'ticketing_admission_poll_operations_total', 'ticketing_admission_poll_rank_lookups_total') {
            $query = [Uri]::EscapeDataString("$name{job=`"booking`"}")
            $response = Invoke-RestMethod "$prometheusBase/api/v1/query?time=$evaluationSeconds&query=$query" -TimeoutSec 5
            if ($response.status -ne 'success' -or !$response.data.result.Count) {
                $issues.Add("Booking did not expose $name at the planned boundary.")
                continue
            }
            foreach ($sample in $response.data.result) {
                $instance = $sample.metric.instance
                if (!$nodes.Contains($instance)) {
                    $nodes[$instance] = [ordered]@{ port = $instance; samples = [Collections.Generic.List[string]]::new() }
                }
                $nodes[$instance].samples.Add("$name{path=`"$($sample.metric.path)`"} $($sample.value[1])")
            }
        }
    } catch {
        $issues.Add("Booking metric query failed. $($_.Exception.Message)")
    }
    $snapshot.nodes = @($nodes.Values)
    $snapshot.bookingMetricsReceivedAt = [DateTimeOffset]::UtcNow.ToString('o')
    $snapshot.errors = $issues.ToArray()
    Save-RunnerJson (Join-Path $run "metrics-$Phase.json") $snapshot
    if ($issues.Count) {
        if (!$metadata.counterSnapshotIssues) { $metadata.counterSnapshotIssues = [ordered]@{} }
        $metadata.counterSnapshotIssues[$Phase] = $issues.ToArray()
        Save-RunMetadata
        Write-Warning "$Phase counter snapshot has incomplete coverage. See metrics-$Phase.json."
    }
}
