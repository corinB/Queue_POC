function Get-SplitRedisEvidence($ids, $sql, $holdIds, [string]$runId, [string]$Phase) {
    $runBuyer = '^booking:buyer:' + [regex]::Escape($runId) + '-(q|normal|refund_prep)-[^:]+$'
    $owners = @(docker @ComposeArgs exec -T redis redis-cli --raw --scan --pattern "booking:buyer:$runId-*")
    if ($LASTEXITCODE -ne 0) { throw 'Redis booking ownership discovery failed' }
    $owners = @($owners | Where-Object { $_ -cmatch $runBuyer } | Sort-Object -Unique -CaseSensitive |
        ForEach-Object { $_.Substring('booking:buyer:'.Length) })
    $entries = if ($Phase -eq 'Live') {
        $sql.reservations | Where-Object pending
        $sql.preparations | Where-Object status -eq 'PREPARED'
        $sql.releases | Where-Object { !$_.registered_at }
    } else { $sql.reservations; $sql.preparations; $sql.releases }
    $entryIds = @($entries | ForEach-Object { $_.entry_id } | Where-Object { $_ } | Sort-Object -Unique -CaseSensitive)
    $lua = (Get-Content -LiteralPath "$PSScriptRoot/read-split-evidence.lua") -join ' '
    $sets = @{ entries = $entryIds; owners = $owners; holds = $holdIds }
    # Bound every Lua call, but stream the batch commands through one redis-cli invocation.
    $chunkSize = 128
    $commands = [System.Collections.Generic.List[string]]::new()
    $maxItems = [Math]::Max($entryIds.Count, [Math]::Max($owners.Count, $holdIds.Count))
    for ($offset = 0; $offset -lt [Math]::Max(1, $maxItems); $offset += $chunkSize) {
        $screeningJson = ConvertTo-Json -InputObject @(if ($offset -eq 0) { $ids }) -Compress
        $arguments = @($screeningJson)
        foreach ($kind in 'entries','owners','holds') {
            $arguments += ConvertTo-Json -InputObject @($sets[$kind] | Select-Object -Skip $offset -First $chunkSize) -Compress
        }
        $tokens = @($lua) + $arguments | ForEach-Object { "'" + $_.Replace("'", "\'") + "'" }
        $commands.Add("EVAL_RO $($tokens[0]) 0 $($tokens[1..4] -join ' ')")
    }
    $replies = @($commands | docker @ComposeArgs exec -T redis redis-cli --raw)
    if ($LASTEXITCODE -ne 0 -or $replies.Count -ne $commands.Count) { throw 'Redis split evidence query failed or returned an incomplete batch' }
    $result = @{ screenings = @{}; entries = @{}; owners = @{}; holds = @{}; active = @(); unlinked = @() }
    foreach ($raw in $replies) {
        $part = $raw | ConvertFrom-Json -AsHashtable -DateKind String
        foreach ($kind in 'screenings','entries','owners','holds') {
            if ($part[$kind] -isnot [System.Collections.IDictionary]) { throw "Missing split Redis $kind evidence" }
            foreach ($key in $part[$kind].Keys) { $result[$kind][$key] = $part[$kind][$key] }
        }
    }
    $result.active = @(foreach ($id in $result.entries.Keys) {
        $entry = $result.entries[$id]
        if ($entry.screeningId -in $ids -and $entry.status -in 'PREPARING','PREPARATION_CLOSING','ADMITTED') {
            @{ entryId = $id; screeningId = $entry.screeningId; buyerId = $entry.buyerId; status = $entry.status
                owner = $entry.owner; reservationId = $entry.reservationId; entryReservationId = $entry.reservationId }
        }
    })
    $result
}

function Test-SplitReleaseIdentity($actual, $expected) {
    if ($actual -isnot [System.Collections.IDictionary]) { return $false }
    foreach ($pair in @(@('entryId','entry_id'), @('screeningId','screening_id'), @('buyerId','buyer_id'),
            @('reservationId','reservation_id'), @('eventId','event_id'), @('outcome','outcome'))) {
        if (!$actual[$pair[0]] -or $actual[$pair[0]] -cne $expected[$pair[1]]) { return $false }
    }
    [string]$actual.orderId -ceq [string]$expected.order_id -and
        $actual.eventType -ceq 'CheckoutReleaseReady' -and $actual.schemaVersion -eq 1 -and $actual.occurredAt -and
        ([datetimeoffset]$actual.occurredAt) -eq ([datetimeoffset]$expected.occurred_at)
}

function Get-SplitEvidenceIssues($sql, $redis, $payments, $ids, [string]$Phase) {
    $prepared = @{}; $reservations = @{}; $releases = @{}; $sales = @{}; $orders = @{}
    foreach ($row in $sql.preparations) { $prepared[$row.entry_id] = $row }
    foreach ($row in $sql.reservations) { $reservations[$row.entry_id] = $row }
    foreach ($row in $sql.releases) { $releases[$row.entry_id] = $row }
    foreach ($row in $sql.sales) { $sales[$row.reservation_id] = $true }
    foreach ($row in $payments) { $orders[$row.orderId] = $row }

    foreach ($buyer in $redis.owners.Keys) {
        $id = $redis.owners[$buyer]
        $owned = $redis.entries[$id]
        if (!$owned.status -or $owned.buyerId -cne $buyer -or $owned.status -eq 'ENDED') { "Invalid active booking owner $buyer -> $id" }
    }
    foreach ($id in $redis.entries.Keys) {
        $entry = $redis.entries[$id]
        if ($entry.screeningId -notin $ids) { continue }
        if ($entry.status -in 'WAITING','PREPARING','PREPARATION_CLOSING','ADMITTED' -and $entry.owner -cne $id) {
            "Booking entry $id has no matching buyer owner"
        }
        if ($entry.status -eq 'ADMITTED' -and (!$reservations[$id] -or $entry.reservationId -cne $reservations[$id].reservation_id -or
                $entry.screeningId -cne $reservations[$id].screening_id -or $entry.buyerId -cne $reservations[$id].buyer_id)) {
            "Booking entry $id has no matching PostgreSQL reservation"
        }
        if ($entry.pendingScore -and !$releases[$id]) { "Booking entry $id is indexed for return without PostgreSQL work" }
        if ($Phase -eq 'Settled' -and $entry.due) { "Booking entry $id still has due preparation work" }
    }
    foreach ($row in $sql.preparations) {
        if ($Phase -eq 'Settled' -and $row.status -eq 'PREPARED') { "Booking entry $($row.entry_id) still has a PREPARED PostgreSQL row" }
    }
    foreach ($row in $sql.reservations) {
        $id = $row.entry_id
        $sold = $sales[$row.reservation_id]
        $outcome = if ($sold) { 'SOLD' } elseif ($row.status -in 'DECLINED','EXPIRED','ABANDONED') { $row.status }
        if ($outcome -and (!$releases[$id] -or $releases[$id].outcome -cne $outcome)) {
            "Reservation $($row.reservation_id) lacks a matching $outcome return record"
        }
        if ($sold -and $Phase -eq 'Settled') {
            $attempt = $row.approval_attempt
            $approved = @($orders[$row.order_id].approvals | Where-Object { $_.status -ceq 'APPROVED' })
            if ($attempt.status -cne 'APPROVED' -or $approved.Count -ne 1 -or !$attempt.attemptId -or
                $approved[0].attemptId -cne $attempt.attemptId -or $approved[0].pgPaymentKey -cne $attempt.pgPaymentKey -or
                $approved[0].amountInWon -ne $row.approval_amount -or !$approved[0].firstSentAt -or !$approved[0].confirmedAt -or
                ([datetimeoffset]$approved[0].firstSentAt) -ge ([datetimeoffset]$row.deadline)) {
                "Reservation $($row.reservation_id) lacks one matching confirmed approval sent before its deadline"
            }
        }
    }
    foreach ($row in $sql.releases) {
        $id = $row.entry_id
        $entry = $redis.entries[$id]
        $reservation = $reservations[$id]
        if (!$reservation -or $row.reservation_id -cne $reservation.reservation_id -or $row.screening_id -cne $reservation.screening_id -or
            $row.buyer_id -cne $reservation.buyer_id -or $row.order_id -cne $reservation.order_id) {
            "Return record for booking entry $id does not identify its original reservation"
        }
        if ($row.registered_at -and ($entry -or $Phase -eq 'Settled') -and !(Test-SplitReleaseIdentity $entry.work $row)) {
            "Redis return projection for booking entry $id does not match PostgreSQL"
        }
        if ($Phase -eq 'Settled' -and (!$row.registered_at -or $entry.pendingScore -or $entry.status -cne 'ENDED' -or
                $entry.reason -cne 'PURCHASE_ENDED' -or $entry.owner -ceq $id -or !(Test-SplitReleaseIdentity $entry.applied $row) -or
                !$entry.applied.appliedAt)) {
            "Return work for booking entry $id has no completed Redis application"
        }
    }
}
