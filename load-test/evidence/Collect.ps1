#Requires -Version 7.5
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$SeedPath,
    [Parameter(Mandatory)][string]$OutputPath,
    [ValidateSet('Live', 'Settled')][string]$Phase = 'Settled',
    [string]$OpsBase = 'http://127.0.0.1:18181',
    [switch]$RequireNormalPurchases,
    [switch]$RequireCompletedRefund,
    [switch]$RequireAllRefunds,
    [switch]$Stage3,
    [ValidatePattern('^[a-zA-Z0-9_-]{1,64}$')][string]$RunId
)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/Common.ps1"
. "$PSScriptRoot/Assertions.ps1"
if ($Stage3) { . "$PSScriptRoot/Split.ps1" }

$evidence = [ordered]@{ phase = $Phase; startedAt = [DateTimeOffset]::UtcNow.ToString('o')
    screenings = [ordered]@{}; errors = [System.Collections.Generic.List[string]]::new() }
try {
    $seed = Get-Content -LiteralPath $SeedPath -Raw | ConvertFrom-Json -AsHashtable -DateKind String
    if ($Stage3) {
        if (!$RunId -or $seed.stage -ne 3 -or $seed.runId -cne $RunId) { throw 'Stage3 seed does not match the requested RunId' }
        $evidence.stage = 3
        $evidence.runId = $RunId
        $evidence.observations = [System.Collections.Generic.List[string]]::new()
    } elseif ($seed.stage -eq 3) { throw 'Stage3 seed requires Stage3 settlement mode' }
    $ids = foreach ($role in @('queueA', 'queueB', 'normalA', 'normalB', 'refund')) {
        ([guid]$seed.screenings[$role]).ToString()
    }
    if (@($ids | Select-Object -Unique).Count -ne 5 -or [guid]::Empty.ToString() -in $ids) {
        throw 'Expected five distinct screening IDs'
    }
    $where = ($ids | ForEach-Object { "'$_'" }) -join ','
    $splitFields = if ($Stage3) {
        ", work::jsonb -> 'attempts' -> (work::jsonb ->> 'activeAttemptId') AS approval_attempt,
               (state::jsonb -> 'approval' -> 'total' ->> 'won')::bigint AS approval_amount"
    }
    $splitSql = if ($Stage3) {
        @"
    , 'preparations', coalesce((SELECT jsonb_agg(to_jsonb(t)) FROM (
        SELECT entry_id, screening_id, buyer_id, reservation_id, status FROM admission_preparation WHERE screening_id IN ($where)
    ) t), '[]'::jsonb)
    , 'releases', coalesce((SELECT jsonb_agg(to_jsonb(t)) FROM (
        SELECT entry_id, screening_id, buyer_id, reservation_id, order_id, outcome, event_id, occurred_at, registered_at
        FROM checkout_release_work WHERE screening_id IN ($where)
    ) t), '[]'::jsonb)
"@
    }
    $query = @"
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SELECT jsonb_build_object(
    'observedAt', statement_timestamp(),
    'stock', coalesce((SELECT jsonb_agg(to_jsonb(t)) FROM (
        SELECT s.screening_id, s.total_quantity, s.sold_quantity, s.version,
               sc.opened, sc.checkout_capacity, sc.waiting_limit
        FROM screening_stock s JOIN screening sc USING (screening_id)
        WHERE s.screening_id IN ($where)
    ) t), '[]'::jsonb),
    'sales', coalesce((SELECT jsonb_agg(to_jsonb(t)) FROM (
        SELECT hold_id, screening_id, reservation_id, quantity, restored
        FROM screening_sale WHERE screening_id IN ($where)
    ) t), '[]'::jsonb),
    'reservations', coalesce((SELECT jsonb_agg(to_jsonb(t)) FROM (
        SELECT reservation_id, screening_id, entry_id, order_id, buyer_id, deadline, pending, actionable,
               state::jsonb ->> 'status' AS status,
               (state::jsonb ->> 'issuedQuantity')::integer AS issued,
               state::jsonb ->> 'currentCancellationId' AS cancellation,
               state::jsonb -> 'cancellations' -> (state::jsonb ->> 'currentCancellationId') AS refund,
               state::jsonb -> 'ticketsCancelled' AS tickets_cancelled,
               state::jsonb -> 'hold' ->> 'holdId' AS hold,
               (state::jsonb ->> 'saleRestored')::boolean AS sale_restored,
               (work::jsonb ->> 'restorationPending')::boolean AS restoration_pending$splitFields
        FROM reservation_state WHERE screening_id IN ($where)
    ) t), '[]'::jsonb)$splitSql);
COMMIT;
"@
    $sql = Get-LoadSql ticket_availability $query
    $evidence.availabilitySql = $sql
    $refundReservations = @($sql.reservations.Where({ $_.refund.refundId }))
    $payments = @()
    $paymentOrderIds = if ($Stage3 -and $Phase -eq 'Settled') { $sql.reservations.order_id | Select-Object -Unique }
        else { $refundReservations.order_id }
    $paymentOrderIds = @($paymentOrderIds | Where-Object { $_ })
    if ($paymentOrderIds.Count -gt 0) {
        $orders = ($paymentOrderIds | ForEach-Object { "'" + $_.Replace("'", "''") + "'" }) -join ','
        $approvals = if ($Stage3 -and $Phase -eq 'Settled') {
            @"
    , 'approvals', coalesce((SELECT jsonb_agg(jsonb_build_object(
        'attemptId', r.payload::jsonb -> 'request' ->> 'id',
        'pgPaymentKey', r.payload::jsonb -> 'request' ->> 'pgPaymentKey',
        'amountInWon', (r.payload::jsonb -> 'request' ->> 'amountInWon')::bigint,
        'status', r.payload::jsonb ->> 'status',
        'firstSentAt', r.payload::jsonb ->> 'firstSentAt',
        'confirmedAt', r.payload::jsonb ->> 'confirmedAt'
    )) FROM payment_receipt r WHERE r.order_id = payment_order.order_id AND r.kind = 'APPROVAL'), '[]'::jsonb)
"@
        }
        $payments = Get-LoadSql payments @"
BEGIN READ ONLY;
SELECT coalesce(jsonb_agg(jsonb_build_object(
    'orderId', order_id,
    'refunds', snapshot::jsonb -> 'refunds',
    'receipts', coalesce((SELECT jsonb_agg(jsonb_build_object(
        'refundId', r.payload::jsonb -> 'request' ->> 'id',
        'status', r.payload::jsonb ->> 'status',
        'confirmedAt', r.payload::jsonb ->> 'confirmedAt'
    )) FROM payment_receipt r WHERE r.order_id = payment_order.order_id AND r.kind = 'REFUND'), '[]'::jsonb)$approvals
)), '[]'::jsonb)
FROM payment_order WHERE order_id IN ($orders);
COMMIT;
"@
    }
    $evidence.paymentsSql = $payments
    $paymentRefunds = @{}
    $paymentReceipts = @{}
    foreach ($payment in $payments) {
        foreach ($receipt in $payment.receipts) {
            $paymentReceipts["$($payment.orderId)/$($receipt.refundId)"] = $receipt
        }
        foreach ($refund in $payment.refunds) {
            $paymentRefunds["$($payment.orderId)/$($refund.transaction.refundId)"] = $refund
        }
    }

    $holdIds = @($refundReservations | Where-Object { $_.hold } | ForEach-Object { $_.hold })
    $evidence.redisObservedFrom = [DateTimeOffset]::UtcNow.ToString('o')
    if ($Stage3) {
        $redis = Get-SplitRedisEvidence $ids $sql $holdIds $RunId $Phase
        foreach ($issue in @(Get-SplitEvidenceIssues $sql $redis $payments $ids $Phase)) {
            if ($Phase -eq 'Live') { $evidence.observations.Add($issue) } else { $evidence.errors.Add($issue) }
        }
    } else {
        $screeningArgs = ConvertTo-Json -InputObject @($ids) -Compress
        $holdArgs = ConvertTo-Json -InputObject $holdIds -Compress
        $lua = (Get-Content -LiteralPath "$PSScriptRoot/read-evidence.lua") -join ' '
        $rawRedis = docker @ComposeArgs exec -T redis redis-cli --raw EVAL_RO $lua 0 $screeningArgs $holdArgs
        if ($LASTEXITCODE -ne 0) { throw 'Redis evidence query failed' }
        $redis = $rawRedis | ConvertFrom-Json -AsHashtable -DateKind String
    }
    $evidence.redis = $redis
    $evidence.redisObservedThrough = [DateTimeOffset]::UtcNow.ToString('o')
    if (@($redis.unlinked | Where-Object { $_ -is [string] }).Count -gt 0) { $evidence.errors.Add('Redis has active deadlines without underlying entry evidence') }
    $duplicateBuyers = @($redis.active | Where-Object { $_.buyerId } | Group-Object -Property { $_.buyerId } | Where-Object Count -gt 1)

    foreach ($role in $seed.screenings.Keys) {
        $id = $seed.screenings[$role]
        $stock = @($sql.stock.Where({ $_.screening_id -eq $id }))
        if ($stock.Count -ne 1 -or -not $stock[0].opened -or $null -eq $redis.screenings[$id].stock[0]) {
            $evidence.errors.Add("$role has no initialized stock")
            continue
        }
        $reservationRows = @($sql.reservations.Where({ $_.screening_id -eq $id }))
        $saleRows = @($sql.sales.Where({ $_.screening_id -eq $id }))
        $active = @($redis.active | Where-Object { $_.screeningId -eq $id })
        $saleByReservation = @{}
        foreach ($sale in $saleRows) {
            if (-not $saleByReservation.ContainsKey($sale.reservation_id)) {
                $saleByReservation[$sale.reservation_id] = [System.Collections.Generic.List[object]]::new()
            }
            $saleByReservation[$sale.reservation_id].Add($sale)
        }
        $validIssued = 0
        $issuanceMismatches = 0
        $refunds = foreach ($row in $reservationRows) {
            $sale = $saleByReservation[$row.reservation_id]
            $valid = if ($row.status -eq 'CANCELLED') { 0 } else { [int]$row.issued }
            $validIssued += $valid
            $outstanding = @($sale | Where-Object { $_ -and -not $_.restored })
            if (($valid -gt 0 -and ($outstanding.Count -ne 1 -or $outstanding[0].quantity -ne $valid -or
                $outstanding[0].hold_id -ne $row.hold)) -or ($valid -eq 0 -and $outstanding.Count -gt 0)) {
                $issuanceMismatches++
            }
            if (-not $row.refund.refundId) { continue }
            $refundId = $row.refund.refundId
            $paymentKey = "$($row.order_id)/$refundId"
            $payment = $paymentRefunds[$paymentKey]
            $receipt = $paymentReceipts[$paymentKey]
            $hold = if ($row.hold) { $redis.holds[$row.hold] }
            @{
                refundId = $refundId; requestId = $row.refund.requestId; requestedAt = $row.refund.requestedAt
                reservationId = $row.reservation_id; orderId = $row.order_id; holdId = $row.hold
                quantity = $row.issued; reservationRefundStatus = $row.refund.status
                paymentAcceptedAt = $payment.acceptedAt; paymentConfirmation = $payment.progress.confirmation
                paymentConfirmedAt = $receipt.confirmedAt; paymentReceiptStatus = $receipt.status
                approved = $payment.progress.confirmation.result -eq 'APPROVED'
                cancelled = $row.status -eq 'CANCELLED' -and $row.tickets_cancelled.refundId -eq $refundId -and
                    $row.tickets_cancelled.quantity -eq $row.issued -and $row.tickets_cancelled.holdId -eq $row.hold -and
                    $row.tickets_cancelled.reservationId -eq $row.reservation_id -and $row.tickets_cancelled.screeningId -eq $id
                sourceRestored = $row.sale_restored -and $sale.Count -eq 1 -and $sale[0].restored -and
                    $sale[0].quantity -eq $row.issued -and $sale[0].hold_id -eq $row.hold
                redisApplied = $hold.Count -eq 5 -and $hold[0] -eq $id -and $hold[1] -eq $row.reservation_id -and
                    $hold[2] -eq [string]$row.issued -and $hold[3] -eq 'CONSUMED' -and $hold[4] -eq '1'
            }
        }
        $bin = $redis.screenings[$id]
        $screen = [ordered]@{
            role = $role; screeningId = $id; total = $stock[0].total_quantity; sold = $stock[0].sold_quantity
            available = [int]$bin.stock[1]; held = [int]$bin.stock[2]; capacity = [int]$bin.admission[0]
            paying = [int]$bin.admission[1]; waiting = $bin.waiting; issued = $validIssued
            pending = @($reservationRows.Where({ $_.pending })).Count
            saleQuantity = [int](($saleRows.Where({ -not $_.restored }) | Measure-Object -Property { $_.quantity } -Sum).Sum)
            duplicateSales = @($saleByReservation.Values.Where({ $_.Count -gt 1 })).Count
            issuanceMismatches = $issuanceMismatches; duplicateTickets = @($reservationRows.Where({
                $_.issued -gt 19 -or $_.issued -lt 0
            })).Count
            duplicateAdmissions = @($duplicateBuyers.Where({ $_.Group.screeningId -contains $id })).Count
            admissionMismatches = if ($Stage3) { @($active.Where({ -not $_.buyerId -or $_.owner -cne $_.entryId })).Count }
                else { @($active.Where({ $_.status -ne 'ADMITTED' -or -not $_.buyerId -or
                    $_.owner -ne $_.entryId -or $_.entryReservationId -ne $_.reservationId })).Count }
            refunds = @($refunds | Where-Object { $_ })
        }
        if ($screen.paying -ne $active.Count) { $screen.admissionMismatches++ }
        if ($Stage3) {
            $screen.checkoutReleasePending = 0
            $screen.checkoutReleaseUnobserved = 0
            foreach ($release in $sql.releases | Where-Object screening_id -eq $id) {
                $entry = $redis.entries[$release.entry_id]
                if (!$release.registered_at) {
                    $screen.checkoutReleasePending++
                } elseif ($Phase -eq 'Live' -and !$redis.entries.ContainsKey($release.entry_id)) {
                    $screen.checkoutReleaseUnobserved++
                } elseif (!$entry.applied -or $entry.pendingScore) {
                    $screen.checkoutReleasePending++
                }
            }
            if ($Phase -eq 'Live' -and ($screen.admissionMismatches -or $screen.duplicateAdmissions)) {
                $evidence.observations.Add("$role sampled ownership differs from checkout count or has duplicate observations")
                $screen.sampledAdmissionMismatches = $screen.admissionMismatches
                $screen.sampledDuplicateAdmissions = $screen.duplicateAdmissions
                $screen.admissionMismatches = 0
                $screen.duplicateAdmissions = 0
            }
        }
        $evidence.screenings[$role] = $screen
        if ($screen.total -ne $seed.events[$role].totalAllocation -or [int]$bin.stock[0] -ne $screen.total -or
            $stock[0].checkout_capacity -ne $screen.capacity -or $stock[0].waiting_limit -ne [int]$bin.admission[3] -or
            ($Stage3 -and $bin.admission[1] -isnot [string]) -or $null -eq $bin.admission[1]) {
            $evidence.errors.Add("$role original stock or checkout configuration changed")
        }
        foreach ($message in @(Get-EvidenceErrors $screen $Phase)) { $evidence.errors.Add($message) }
        if ($RequireNormalPurchases -and $role -like 'normal*' -and $screen.issued -le 0) {
            $evidence.errors.Add("$role has no valid issued tickets")
        }
        if ($role -eq 'refund') {
            $completed = @($screen.refunds.Where({ $_.approved -and $_.cancelled -and $_.sourceRestored -and $_.redisApplied }))
            if ($RequireCompletedRefund -and $completed.Count -eq 0) { $evidence.errors.Add('No completed refund') }
            if ($RequireCompletedRefund -and $Stage3 -and ($screen.issued -ne 0 -or
                    @($completed.Where({ $_.quantity -ne 19 })).Count -gt 0)) {
                $evidence.errors.Add('Expected completed refunds of 19 tickets each and no valid refund-cohort tickets')
            }
            if ($RequireAllRefunds -and ($completed.Count -ne 100 -or $screen.issued -ne 0 -or
                @($completed.Where({ $_.quantity -ne 19 })).Count -gt 0)) {
                $evidence.errors.Add('Expected 100 completed refunds of 19 tickets each and no remaining valid refund-cohort tickets')
            }
        }
    }
    $evidence.operations = [ordered]@{}
    if ($Phase -eq 'Settled') {
        foreach ($screen in $evidence.screenings.Values) {
            $evidence.operations[$screen.role] = Invoke-RestMethod "$OpsBase/ops/v1/screenings/$($screen.screeningId)" -TimeoutSec 3
        }
    }
} catch {
    $evidence.errors.Add($_.ToString())
} finally {
    $evidence.finishedAt = [DateTimeOffset]::UtcNow.ToString('o')
    $evidence.passed = $evidence.errors.Count -eq 0
    $target = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($OutputPath)
    [void](New-Item -ItemType Directory -Force (Split-Path -Parent $target))
    Save-EvidenceJson $target $evidence
}
if (-not $evidence.passed) {
    foreach ($message in $evidence.errors) { [Console]::Error.WriteLine($message) }
    exit 1
}
