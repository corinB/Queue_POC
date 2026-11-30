$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/Assertions.ps1"
function Assert-Count($expected, $actual, $case) {
    if ($expected -ne @($actual).Count) { throw "$case expected $expected errors, actual $(@($actual).Count): $actual" }
}
$screen = @{ role = 'normalA'; total = 100; sold = 2; available = 98; held = 0; paying = 0; capacity = 10
    issued = 2; saleQuantity = 2; pending = 0; duplicateTickets = 0; duplicateSales = 0; issuanceMismatches = 0; duplicateAdmissions = 0; admissionMismatches = 0
    refunds = @() }
Assert-Count 0 @(Get-EvidenceErrors $screen Settled) 'settled sale'
$screen.held = 1
Assert-Count 2 @(Get-EvidenceErrors $screen Settled) 'held and conservation mismatch'
Assert-Count 0 @(Get-EvidenceErrors $screen Live) 'independent snapshots can differ during work'
$screen.held = 0
$screen.paying = 11
Assert-Count 1 @(Get-EvidenceErrors $screen Live) 'checkout capacity'
$screen.paying = 0
$screen.duplicateAdmissions = 1
Assert-Count 1 @(Get-EvidenceErrors $screen Live) 'two admitted entries for one buyer'
$screen.duplicateAdmissions = 0
$screen.role = 'refund'
$screen.refunds = @(@{ refundId = 'refund-1'; reservationId = 'reservation-1'; approved = $true
    cancelled = $true; sourceRestored = $true; redisApplied = $false })
Assert-Count 1 @(Get-EvidenceErrors $screen Settled) 'approved restore missing Redis'
$screen.refunds[0].redisApplied = $true
Assert-Count 0 @(Get-EvidenceErrors $screen Settled) 'fully restored refund'
'7 evidence assertions passed'
