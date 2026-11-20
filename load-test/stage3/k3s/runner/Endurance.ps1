function Prepare-EnduranceRefunds {
    $preparation = $metadata.refundPreparation
    $preparation.startedAt = [DateTimeOffset]::UtcNow.ToString('o')
    Save-RunMetadata
    Write-Output "Preparing $fixtureCount paid reservations for the refund schedule."
    $preparationLog = Join-Path $run 'prep-audit.log'
    & $kubectl @kubeArgs exec "pod/$pod" -- k6 run --include-system-env-vars --no-color --quiet `
        --log-format=raw --log-output=stdout -e MODE=endurance-prep -e ADAPTIVE_POLLING=false `
        -e SUMMARY_PATH=/work/prep-summary.json /script/stage1.js |
        Set-Content -LiteralPath $preparationLog -Encoding utf8
    $preparation.k6Exit = $LASTEXITCODE
    $preparation.finishedAt = [DateTimeOffset]::UtcNow.ToString('o')
    Save-RunMetadata
    if ($preparation.k6Exit -ne 0) { throw "Refund preparation failed. See $preparationLog." }

    $fixtures = @(foreach ($line in [IO.File]::ReadLines($preparationLog)) {
        if (!$line.StartsWith('AUDIT {', [StringComparison]::Ordinal) -or $line -notmatch '"type":"refund_fixture"') { continue }
        $row = $line.Substring(6) | ConvertFrom-Json -DateKind String
        if ($row.outcome -eq 'issued') { $row }
    })
    $fixtures = @($fixtures | Sort-Object fixtureId)
    $preparation.issued = $fixtures.Count
    $invalid = @($fixtures | Where-Object {
        $_.runId -cne $RunId -or $_.screeningId -ne $screenings.refund -or $_.issuedQuantity -ne 19 -or
            $_.validQuantity -ne 19 -or !$_.reservationId -or $_.buyerId -cne "$RunId-refund_prep-$($_.fixtureId)"
    })
    if ($fixtures.Count -ne $fixtureCount -or $invalid.Count -or
        ($fixtures.fixtureId -join ',') -ne ((0..($fixtureCount - 1)) -join ',') -or
        @($fixtures.reservationId | Sort-Object -Unique).Count -ne $fixtureCount) {
        throw "Expected $fixtureCount distinct issued refund fixtures. See $preparationLog."
    }

    $appliedScript = @'
local total = 0
for _, id in ipairs(ARGV) do
    total = total + redis.call("EXISTS", "booking:checkout-release:applied:" .. id)
end
return total
'@
    $entryIds = @($fixtures.entryId)
    $applicationDeadline = [DateTimeOffset]::UtcNow.AddSeconds(20)
    do {
        $applied = & $kubectl @kubeArgs exec deploy/redis -- redis-cli --raw EVAL_RO $appliedScript 0 @entryIds
        if ($LASTEXITCODE -ne 0 -or $applied -notmatch '^\d+$') { throw 'Could not read refund fixture quota returns.' }
        if ([int]$applied -eq $fixtureCount) { break }
        if ([DateTimeOffset]::UtcNow -ge $applicationDeadline) { throw "Only $applied of $fixtureCount refund fixture quotas were returned." }
        Start-Sleep -Milliseconds 250
    } while ($true)
    $preparation.quotaReturnsApplied = [int]$applied
    $preparation.integrityExit = Read-Store 'Settled' 'prep-settled' -Preparation
    $prepared = Get-Content -LiteralPath (Join-Path $run 'prep-settled.json') -Raw | ConvertFrom-Json
    if ($preparation.integrityExit -ne 0 -or $prepared.screenings.refund.issued -ne 19 * $fixtureCount) {
        throw 'Prepared refund stock does not reconcile. See prep-settled.json.'
    }
    $fixturePath = Join-Path $run 'refund-fixtures.json'
    Save-RunnerJson $fixturePath $fixtures
    Get-Content -LiteralPath $fixturePath -Raw | & $kubectl @kubeArgs exec -i "pod/$pod" -- tee /work/refund-fixtures.json | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not upload the refund schedule fixtures to k6.' }
    $launchAt = [DateTimeOffset]::UtcNow.AddSeconds(10)
    $required = $launchAt.AddMilliseconds($plan.refundWaves[-1].scheduledAtMs).AddSeconds(20)
    $earliest = $fixtures.cancellationDeadline | ForEach-Object { [DateTimeOffset]::Parse($_) } |
        Sort-Object | Select-Object -First 1
    $preparation.earliestCancellationDeadline = $earliest.ToString('o')
    $preparation.requiredCancellationDeadline = $required.ToString('o')
    $preparation.ready = $earliest -gt $required
    $metadata.plannedStart = $launchAt.ToString('o')
    Save-RunMetadata
    if (!$preparation.ready) { throw 'Refund fixtures expire before the last scheduled wave.' }
}

function Save-EnduranceDrain {
    $keys = foreach ($id in $screenings.Values) {
        "booking:screening:${id}:admission"
        "ticket:screening:${id}:stock"
        "booking:screening:${id}:waiting"
    }
    $read = @'
local result = {time = redis.call("TIME"), screenings = {}}
for index = 1, #KEYS, 3 do
    result.screenings[#result.screenings + 1] = {
        checkout = tonumber(redis.call("HGET", KEYS[index], "checkoutCount")),
        held = tonumber(redis.call("HGET", KEYS[index + 1], "held")),
        waiting = redis.call("ZCARD", KEYS[index + 2])
    }
end
result.releasePending = redis.call("ZCARD", "booking:checkout-release:pending")
result.preparationDue = redis.call("ZCARD", "booking:preparation:due")
return cjson.encode(result)
'@
    $raw = & $kubectl @kubeArgs exec deploy/redis -- redis-cli --raw EVAL_RO $read $keys.Count @keys
    if ($LASTEXITCODE -ne 0) { throw 'Could not collect the 35-second Redis drain checkpoint.' }
    $snapshot = $raw | ConvertFrom-Json -AsHashtable
    if (!$snapshot.time -or $snapshot.screenings.Count -ne 5) { throw 'Redis drain evidence is incomplete.' }
    $observedMs = ([long]$snapshot.time[0] * 1000) + [long][Math]::Floor([long]$snapshot.time[1] / 1000)
    $roles = @($screenings.Keys)
    for ($index = 0; $index -lt $roles.Count; $index++) {
        $snapshot.screenings[$index].role = $roles[$index]
        $snapshot.screenings[$index].screeningId = $screenings[$roles[$index]]
    }
    $snapshot.runId = $RunId
    $snapshot.targetMs = $metadata.drainEndMs
    $snapshot.observedMs = $observedMs
    $snapshot.offsetMs = $observedMs - $metadata.drainEndMs
    Save-RunnerJson (Join-Path $run 'drain-35s.json') $snapshot
}

function Save-EnduranceWindows {
    $start = [long][Math]::Ceiling($metadata.stableStartMs / 1000.0) + 300
    $end = $start + 3300
    $labels = '{run_id="' + $RunId + '",phase="stable"}'
    $expressions = @(
        foreach ($metric in 'queue_poll_planned', 'queue_poll_sent', 'queue_poll_dispatched', 'queue_poll_completed',
                'queue_poll_missed', 'active_waiting_expired', 'workload_http_responses', 'workload_http_5xx', 'workload_http_transport_errors') {
            "sum(increase(k6_${metric}_total$labels[5m]))"
        }
        "histogram_quantile(0.95, sum(rate(k6_queue_poll_ms_seconds$labels[5m])))"
    )
    $queries = foreach ($expression in $expressions) {
        try {
            $encoded = [Uri]::EscapeDataString($expression)
            $response = Invoke-RestMethod "$prometheusBase/api/v1/query_range?start=$start&end=$end&step=300&query=$encoded" -TimeoutSec 20
            @{ expression = $expression; data = $response.data }
        } catch {
            @{ expression = $expression; error = $_.Exception.Message }
        }
    }
    Save-RunnerJson (Join-Path $run 'prometheus-endurance-windows.json') @{ queries = @($queries) }
}
