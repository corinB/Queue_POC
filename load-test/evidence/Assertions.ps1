function Get-EvidenceErrors($screen, [string]$phase) {
    $role = $screen.role
    if ($screen.total -le 0 -or $screen.available -lt 0 -or $screen.held -lt 0 -or
        $screen.available + $screen.held -gt $screen.total -or $screen.sold -lt 0 -or
        $screen.sold -gt $screen.total) { "$role inventory out of bounds" }
    if ($screen.capacity -le 0 -or $screen.paying -lt 0 -or $screen.paying -gt $screen.capacity) {
        "$role checkout capacity violated"
    }
    if ($screen.duplicateAdmissions -gt 0) { "$role simultaneous duplicate admissions" }
    if ($screen.admissionMismatches -gt 0) { "$role inconsistent active admissions or buyer ownership" }
    if ($screen.duplicateTickets -gt 0 -or $screen.duplicateSales -gt 0) { "$role duplicate issuance or sale evidence" }
    if ($screen.saleQuantity -ne $screen.sold) { "$role stock and sale ledger disagree" }
    if ($phase -eq 'Settled') {
        if ($screen.available + $screen.held + $screen.sold -ne $screen.total) { "$role stock is not conserved" }
        if ($screen.held -ne 0 -or $screen.paying -ne 0 -or $screen.pending -ne 0) {
            "$role has unsettled reservation, stock or checkout work"
        }
        if ($screen.sold -ne $screen.issued -or $screen.issuanceMismatches -gt 0) {
            "$role valid issuance does not match sales by reservation"
        }
        foreach ($refund in $screen.refunds) {
            if (-not ($refund.approved -and $refund.cancelled -and $refund.sourceRestored -and $refund.redisApplied)) {
                "$role refund $($refund.refundId) for $($refund.reservationId) is incomplete"
            }
        }
    }
}
