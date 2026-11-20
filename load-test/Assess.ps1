param(
    [Parameter(Mandatory)][string] $SummaryPath,
    [int[]] $PassedLevels = @()
)

$ErrorActionPreference = 'Stop'
$path = (Resolve-Path -LiteralPath $SummaryPath).Path
$program = @'
import { readFileSync } from 'node:fs';
import { assessPilot, selectLevels } from './levels.mjs';
const summary = JSON.parse(readFileSync(process.argv[2], 'utf8').replace(/^\uFEFF/, ''));
const queue = name => summary.metrics[`${name}{phase:stable}`]?.count ?? 0;
const normal = name => summary.metrics[`${name}{phase:stable,journey:normal}`]?.count ?? 0;
const finding = assessPilot({
    planned: summary.planned.stable.queuePolls,
    sent: summary.metrics['queue_poll_dispatched{phase:stable,scheduled_phase:stable}']?.count ?? 0,
    responses: queue('workload_http_responses'), serverErrors: queue('workload_http_5xx'),
    payments: normal('purchase_payment_submitted'),
}, summary.low);
const qualified = process.argv.slice(3).map(Number);
if (finding.passed) qualified.push(summary.low);
const results = {
    runId: summary.runId, users: summary.low, ...finding,
    schedulerPlanned: queue('queue_poll_planned'), cohortSent: queue('queue_poll_sent'),
    dispatched: queue('queue_poll_dispatched'), completed: queue('queue_poll_completed'),
    transportErrors: queue('workload_http_transport_errors'),
    purchases: normal('purchase_started'), issued: normal('purchase_issued'),
    failed: normal('purchase_failed'), incomplete: normal('purchase_incomplete'),
    queueP95Ms: summary.metrics['queue_poll_ms{phase:stable}']?.['p(95)'] ?? null,
    purchaseP95Ms: summary.metrics['purchase_confirm_ms{phase:stable,journey:normal}']?.['p(95)'] ?? null,
    selected: selectLevels(qualified),
};
console.log(JSON.stringify(results));
'@
Push-Location $PSScriptRoot
try {
    $program | node --input-type=module - $path @PassedLevels
    if ($LASTEXITCODE -ne 0) { throw "Pilot assessment failed ($LASTEXITCODE)" }
} finally {
    Pop-Location
}
