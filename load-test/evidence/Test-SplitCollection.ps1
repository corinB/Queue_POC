#Requires -Version 7.5
$ErrorActionPreference = 'Stop'
$directory = Join-Path ([System.IO.Path]::GetTempPath()) "ticketing-split-evidence-mock-$PID"
[void](New-Item -ItemType Directory -Path $directory)
$runId = 'split-test'
$seed = [ordered]@{ stage = 3; runId = $runId; screenings = [ordered]@{}; events = [ordered]@{} }
$fixtureSql = @{ stock = @(); sales = @(); reservations = @(); preparations = @(); releases = @() }
$fixtureRedis = @{ screenings = @{}; entries = @{}; owners = @{}; holds = @{} }
$fixturePayments = @()
foreach ($role in 'queueA','queueB','normalA','normalB','refund') {
    $id = [guid]::NewGuid().ToString()
    $seed.screenings[$role] = $id
    $seed.events[$role] = @{ totalAllocation = 10 }
    $fixtureSql.stock += @{ screening_id = $id; total_quantity = 10; sold_quantity = 0
        checkout_capacity = 10; waiting_limit = 10000; opened = $true }
    $fixtureRedis.screenings[$id] = @{ stock = @('10','10','0','0'); admission = @('10','0','0','10000'); waiting = 0 }
}
$normal = $seed.screenings.normalA
$buyer = "$runId-normal-1"
$oldEntry = 'entry-normal'
$when = '2026-12-10T10:00:00.123456Z'
$fixtureSql.stock.Where({ $_.screening_id -eq $normal })[0].sold_quantity = 2
$fixtureRedis.screenings[$normal].stock[1] = '8'
$fixtureSql.reservations += @{ entry_id = $oldEntry; reservation_id = 'reservation'; screening_id = $normal; buyer_id = $buyer;
    order_id = 'order'; issued = 2; status = 'CONFIRMED'; hold = 'hold'; pending = $false; deadline = '2026-12-10T10:05:00Z';
    approval_attempt = @{ attemptId = 'attempt'; pgPaymentKey = 'pg-key'; status = 'APPROVED' }; approval_amount = 20000 }
$fixtureSql.sales += @{ hold_id = 'hold'; screening_id = $normal; reservation_id = 'reservation'; quantity = 2; restored = $false }
$fixtureSql.releases += @{ entry_id = $oldEntry; reservation_id = 'reservation'; screening_id = $normal; buyer_id = $buyer;
    order_id = 'order'; event_id = 'event'; outcome = 'SOLD'; occurred_at = $when; registered_at = '2026-12-10T10:00:01Z' }
$work = @{ entryId = $oldEntry; reservationId = 'reservation'; screeningId = $normal; buyerId = $buyer; orderId = 'order';
    eventId = 'event'; eventType = 'CheckoutReleaseReady'; schemaVersion = 1; outcome = 'SOLD'; occurredAt = $when }
$fixtureRedis.entries[$oldEntry] = @{ screeningId = $normal; buyerId = $buyer; reservationId = 'reservation'; status = 'ENDED';
    reason = 'PURCHASE_ENDED'; owner = 'new-entry'; work = $work; applied = $work + @{ appliedAt = '2026-12-10T10:00:02Z' } }
$fixtureRedis.entries['new-entry'] = @{ screeningId = $normal; buyerId = $buyer; status = 'WAITING'; owner = 'new-entry' }
$fixtureRedis.owners[$buyer] = 'new-entry'
$fixturePayments += @{ orderId = 'order'; approvals = @(@{ attemptId = 'attempt'; pgPaymentKey = 'pg-key'; status = 'APPROVED';
    amountInWon = 20000; firstSentAt = '2026-12-10T09:59:59Z'; confirmedAt = $when }) }
function docker {
    $global:LASTEXITCODE = 0
    if ('postgres' -in $args) {
        if ('payments' -in $args) { ConvertTo-Json -InputObject $fixturePayments -Depth 25 -Compress }
        else { $fixtureSql | ConvertTo-Json -Depth 25 -Compress }
    } elseif ('--scan' -in $args) {
        $fixtureRedis.owners.Keys | ForEach-Object { "booking:buyer:$_" }
    } else {
        $fixtureRedis | ConvertTo-Json -Depth 25 -Compress
    }
}
function Invoke-RestMethod { @{ scheduleCheck = 'MATCHED' } }
$seedFile = Join-Path $directory 'seed.json'
$report = Join-Path $directory 'collected.json'
$seed | ConvertTo-Json -Depth 20 | Set-Content $seedFile
try {
    & "$PSScriptRoot/Collect.ps1" -Stage3 -RunId $runId -SeedPath $seedFile -OutputPath $report
    $result = Get-Content -LiteralPath $report -Raw | ConvertFrom-Json -AsHashtable
    if (-not $result.passed -or $result.stage -ne 3 -or $result.runId -ne $runId) {
        throw "Split settlement did not record the scoped evidence. See $report"
    }
    if ($result.screenings.normalA.checkoutReleasePending -ne 0 -or $result.screenings.normalA.issued -ne 2) {
        throw 'Split settlement did not reconcile original sale and return'
    }

    $oldSnapshot = $fixtureRedis.entries[$oldEntry]
    $fixtureRedis.entries.Remove($oldEntry)
    & "$PSScriptRoot/Collect.ps1" -Stage3 -RunId $runId -SeedPath $seedFile -OutputPath $report -Phase Live
    $sampled = Get-Content -LiteralPath $report -Raw | ConvertFrom-Json -AsHashtable
    if (-not $sampled.passed -or $sampled.screenings.normalA.checkoutReleasePending -ne 0 -or
            $sampled.screenings.normalA.checkoutReleaseUnobserved -ne 1) {
        throw 'Live split collection counted an unsampled registered return as pending'
    }
    $fixtureRedis.entries[$oldEntry] = $oldSnapshot

    $fixtureRedis.entries[$oldEntry].applied = $null
    $fixtureRedis.entries[$oldEntry].pendingScore = '1760000000000'
    $fixtureRedis.entries['new-entry'].status = 'PREPARING'
    $fixtureRedis.screenings[$normal].admission[1] = '1'
    & "$PSScriptRoot/Collect.ps1" -Stage3 -RunId $runId -SeedPath $seedFile -OutputPath $report -Phase Live
    $live = Get-Content -LiteralPath $report -Raw | ConvertFrom-Json -AsHashtable
    if (-not $live.passed -or $live.screenings.normalA.paying -ne 1 -or $live.screenings.normalA.checkoutReleasePending -ne 1) {
        throw 'Live split collection rejected valid in-progress work or hid pending return'
    }
    & "$PSScriptRoot/Collect.ps1" -Stage3 -RunId $runId -SeedPath $seedFile -OutputPath $report
    $settled = Get-Content -LiteralPath $report -Raw | ConvertFrom-Json -AsHashtable
    if ($settled.passed -or -not ($settled.errors -match 'no completed Redis application')) {
        throw 'Settled collection accepted a registered but unapplied return'
    }
} finally {
    if (Test-Path -LiteralPath $report) { Remove-Item -LiteralPath $report }
    Remove-Item -LiteralPath $seedFile
    Remove-Item -LiteralPath $directory
}
'split settlement scope fixture passed'
