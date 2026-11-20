$stage2Directory = $PSScriptRoot
$stage2Compose = @('compose', '-p', 'ticketing-load', '-f', (Join-Path $stage2Directory '../compose.yaml'))
if ($Stage3) {
    $stage2Compose[2] = $env:TICKETING_LOAD_COMPOSE_PROJECT ?? 'ticketing-load-stage3'
    $stage2Compose += '-f', (Join-Path $stage2Directory '../compose.stage3.yaml')
}
$traceRegistry = 'admission:stage2:trace:active'

function Invoke-Stage2Redis {
    $result = docker @stage2Compose exec -T redis redis-cli --raw @args
    if ($LASTEXITCODE -ne 0 -or $result -match '^(ERR|WRONGTYPE|NOAUTH)\b') {
        throw "Redis operation failed: $($result -join ' ')"
    }
    $result
}

function Get-Stage2NodeMetrics([string] $cell) {
    $expectedRank = [int]($cell -in 'B','D')
    $expectedBatch = [int]($cell -in 'C','D')
    foreach ($port in 18181,18182) {
        $before = [DateTimeOffset]::UtcNow.ToString('o')
        $body = (Invoke-WebRequest "http://127.0.0.1:$port/actuator/prometheus" -TimeoutSec 5).Content
        $metrics = @($body -split '\r?\n' | Where-Object { $_ -match '^ticketing_admission_(deduplicate_rank_lookup|batch_entry_window|poll_rank_lookups_total|poll_operations_total)(\{| )' })
        foreach ($flag in @(@{name='deduplicate_rank_lookup'; value=$expectedRank}, @{name='batch_entry_window'; value=$expectedBatch})) {
            if (!($metrics -match "^ticketing_admission_$($flag.name)(?:\{[^}]*\})? $($flag.value)(?:\.0+)?(?: |$)")) {
                throw "Expected $($flag.name)=$($flag.value) at port $port for cell $cell"
            }
        }
        if (!($metrics -match '^ticketing_admission_poll_operations_total\{path="ordinary"\} ')) {
            throw "Rank observation is missing at port $port for cell $cell"
        }
        [ordered]@{ port = $port; requestedAt = $before; receivedAt = [DateTimeOffset]::UtcNow.ToString('o'); samples = $metrics }
    }
}

function Get-Stage3NodeMetrics {
    foreach ($port in 18185,18186) {
        $before = [DateTimeOffset]::UtcNow.ToString('o')
        $body = (Invoke-WebRequest "http://127.0.0.1:$port/actuator/prometheus" -TimeoutSec 5).Content
        if ($body -notmatch '(?m)^jvm_memory_used_bytes\{') { throw "Booking metrics missing at port $port" }
        $metrics = @($body -split '\r?\n' | Where-Object { $_ -match '^ticketing_admission_poll_(rank_lookups|operations)_total\{' })
        [ordered]@{ port = $port; requestedAt = $before; receivedAt = [DateTimeOffset]::UtcNow.ToString('o'); samples = $metrics }
    }
}

function Save-Stage2Snapshot([string] $phase, [long] $targetMs) {
    $snapshot = [ordered]@{ targetMs = $targetMs; startedAt = [DateTimeOffset]::UtcNow.ToString('o') }
    $snapshot.nodes = if ($Stage3) { @(Get-Stage3NodeMetrics) } else { @(Get-Stage2NodeMetrics $Stage2Cell) }
    $snapshot.redisRequestedAt = [DateTimeOffset]::UtcNow.ToString('o')
    $snapshot.redis = @(Invoke-Stage2Redis INFO commandstats | Where-Object { $_ -match '^cmdstat_(zrank|eval|evalsha):' })
    $snapshot.redisReceivedAt = [DateTimeOffset]::UtcNow.ToString('o')
    $snapshot | ConvertTo-Json -Depth 8 | Set-Content -Encoding utf8 -LiteralPath (Join-Path $run "metrics-$phase.json")
}

function Initialize-Stage2Burst([string] $screeningId) {
    $holders = foreach ($number in 1..10) {
        $buyer = "$RunId-holder-$number"
        $headers = @{ 'X-Buyer-Id' = $buyer; 'Idempotency-Key' = "$buyer-join" }
        $joined = Invoke-RestMethod "http://127.0.0.1:18180/api/v1/screenings/$screeningId/queue-entries" -Method Post -Headers $headers -TimeoutSec 5
        $entryId = $joined.entry.entryId
        $headers['X-Queue-Token'] = $joined.queueToken
        $headers['Idempotency-Key'] = "$buyer-poll"
        $pollArgs = @{ Method = 'Post'; Headers = $headers; ContentType = 'application/json'; TimeoutSec = 5
            Body = (@{ requestedAt = [DateTimeOffset]::UtcNow.ToString('o') } | ConvertTo-Json -Compress) }
        $poll = Invoke-RestMethod "http://127.0.0.1:18180/api/v1/queue-entries/$entryId/poll" @pollArgs
        if ($poll.status -ne 'ADMITTED' -or !$poll.reservationId) { throw "Could not admit holder $number" }
        [ordered]@{ buyerId = $buyer; entryId = $entryId; reservationId = $poll.reservationId; token = $joined.queueToken }
    }
    $holders | ForEach-Object {
        [ordered]@{ buyerId = $_.buyerId; entryId = $_.entryId; reservationId = $_.reservationId }
    } | ConvertTo-Json -Depth 4 | Set-Content -Encoding utf8 -LiteralPath (Join-Path $run 'burst-holders.json')
    $holders
}

function Invoke-Stage2Burst([long] $targetMs, [string] $screeningId, $holders) {
    $lua = "return {redis.call('HGET', KEYS[1], 'checkoutCount'), redis.call('ZCARD', KEYS[2])}"
    $admitted, $waiting = Invoke-Stage2Redis EVAL $lua 2 "ticket:screening:${screeningId}:admission" "ticket:screening:${screeningId}:waiting"
    $condition = [ordered]@{ checkedAt = [DateTimeOffset]::UtcNow.ToString('o'); targetMs = $targetMs
        admittedCount = [int]$admitted; waitingCount = [int]$waiting }
    $condition | ConvertTo-Json | Set-Content -Encoding utf8 -LiteralPath (Join-Path $run 'burst-precondition.json')
    if ($condition.admittedCount -ne 10 -or $condition.waitingCount -lt 10) {
        throw "Burst precondition failed: admitted=$admitted waiting=$waiting"
    }
    $requestPath = Join-Path $run 'burst-requests.json'
    ConvertTo-Json -InputObject @($holders) -Depth 5 -Compress |
        node (Join-Path $stage2Directory 'burst.mjs') $targetMs $requestPath
    if ($LASTEXITCODE -ne 0) { throw "Abandonment request driver failed ($LASTEXITCODE)" }
}

function Save-Stage2Trace([string] $screeningId) {
    Invoke-Stage2Redis HDEL $traceRegistry $screeningId | Out-Null
    $tracePath = Join-Path $run 'burst-events.jsonl'
    $events = @(Invoke-Stage2Redis LRANGE "admission:stage2:trace:${RunId}:events" 0 -1)
    [IO.File]::WriteAllLines($tracePath, [string[]]$events)
}

function Save-Stage2NginxErrors {
    $from = [DateTimeOffset]::FromUnixTimeMilliseconds($metadata.stableStartMs).ToString('o')
    $until = [DateTimeOffset]::FromUnixTimeMilliseconds($metadata.stableEndMs).ToString('o')
    $lines = @(docker @stage2Compose logs --no-color --no-log-prefix --timestamps --since $from --until $until nginx 2>&1)
    $snapshot = [ordered]@{ from = $from; until = $until; composeExit = $LASTEXITCODE }
    $errors = @($lines | ForEach-Object { [string]$_ } | Where-Object { $_ -match '\[error\].*upstream' })
    $snapshot.upstreamConnectionRefused = if ($snapshot.composeExit -eq 0) {
        @($errors | Where-Object { $_ -match 'connect\(\) failed.*(Connection refused|actively refused)' }).Count
    } else { $null }
    $snapshot.upstreamErrors = $errors
    $snapshot | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath (Join-Path $run 'nginx-stable-errors.json') -Encoding utf8
}
