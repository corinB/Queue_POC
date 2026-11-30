$ErrorActionPreference = 'Stop'
$directory = Join-Path ([System.IO.Path]::GetTempPath()) "ticketing-evidence-mock-$PID"
[void](New-Item -ItemType Directory -Path $directory)
$seed = [ordered]@{ screenings = [ordered]@{}; events = [ordered]@{} }
$fixtureStock = @()
$fixtureRedis = @{ screenings = @{}; active = @{}; holds = @{}; unlinked = @{} }
$fixtureReservations = @()
$fixtureSales = @()
$fixturePayments = @()
foreach ($role in 'queueA','queueB','normalA','normalB','refund') {
    $id = [guid]::NewGuid().ToString()
    $seed.screenings[$role] = $id
    $seed.events[$role] = @{ totalAllocation = 100 }
    $fixtureStock += @{ screening_id = $id; total_quantity = 100; sold_quantity = 0
        checkout_capacity = 10; waiting_limit = 10000; opened = $true }
    $fixtureRedis.screenings[$id] = @{ stock = @('100','100','0','0'); admission = @('10','0','0','10000'); waiting = 0 }
    if ($role -eq 'refund') {
        $fixtureReservations += @{ reservation_id = 'r1'; screening_id = $id; order_id = 'o1'; issued = 19
            status = 'CANCELLED'; hold = 'h1'; pending = $false; sale_restored = $true
            tickets_cancelled = @{ refundId = 'f1'; reservationId = 'r1'; screeningId = $id; holdId = 'h1'; quantity = 19 }
            refund = @{ refundId = 'f1'; requestId = 'rr1'; status = 'APPROVED' } }
        $fixtureSales += @{ hold_id = 'h1'; screening_id = $id; reservation_id = 'r1'; quantity = 19; restored = $true }
        $fixturePayments += @{ orderId = 'o1'; refunds = @(@{ transaction = @{ refundId = 'f1' }
                    progress = @{ confirmation = @{ result = 'APPROVED' } } }) }
        $fixtureRedis.holds.h1 = @($id,'r1','19','CONSUMED','1')
    }
}
function docker {
    $global:LASTEXITCODE = 0
    if ('postgres' -in $args) {
        if ('payments' -in $args) { ConvertTo-Json -InputObject $fixturePayments -Depth 20 -Compress }
        else { @{ stock = $fixtureStock; reservations = $fixtureReservations; sales = $fixtureSales } | ConvertTo-Json -Depth 20 -Compress }
    } else { $fixtureRedis | ConvertTo-Json -Depth 20 -Compress }
}
function Invoke-RestMethod { @{ scheduleCheck = 'MATCHED' } }
$seedFile = Join-Path $directory 'seed.json'
$report = Join-Path $directory 'collected.json'
$seed | ConvertTo-Json -Depth 20 | Set-Content $seedFile
& "$PSScriptRoot/Collect.ps1" -SeedPath $seedFile -OutputPath $report -RequireCompletedRefund
$result = Get-Content -LiteralPath $report -Raw | ConvertFrom-Json
if (-not $result.passed -or -not $result.screenings.refund.refunds[0].redisApplied) {
    throw "Completed refund fixture failed. See $report"
}
Remove-Item -LiteralPath @($report, $seedFile)
Remove-Item -LiteralPath $directory
'completed refund collection fixture passed'
