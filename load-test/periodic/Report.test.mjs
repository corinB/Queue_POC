import assert from 'node:assert/strict';
import test from 'node:test';
import {buildPeriodicReport, comparePeriodicReports} from './Report.mjs';

const start = Date.parse('2026-01-01T00:00:00Z');
const at = offset => new Date(start + offset).toISOString();
const run = {stage: 1, queueStartMs: start, queueUsers: 5000, k6Exit: 0, integrityExit: 0};
const summary = {mode: 'periodic',
    windows: [{phase: 'stable', startMs: 180000, endMs: 1620000}],
    metrics: {
        'queue_poll_ms{phase:stable}': {'p(95)': 5},
        'queue_poll_completed{phase:stable}': {count: 7200},
    },
};
const receipt = {refundId: 'r1', quantity: 19, paymentReceiptStatus: 'APPROVED', paymentConfirmedAt: at(181000),
    approved: true, cancelled: true, sourceRestored: true, redisApplied: true};
const settled = {passed: true, screenings: {refund: {refunds: [receipt]}}};
const purchase = (offset, latency) => ({type: 'purchase', journey: 'normal', outcome: 'issued',
    startedAt: at(offset), firstPaymentAt: at(offset + 100), issuedAt: at(offset + 100 + latency)});

test('retains scheduled waves with missing audit rows and distinguishes database receipt from observed completion', () => {
    const audit = [
        {type: 'refund', scheduledAtMs: 180000, refundId: 'r1', outcome: 'completed',
            events: {requested: at(180300), accepted: at(180500), approved: at(181500), availability_updated: at(240000)}},
        {type: 'refund', scheduledAtMs: 180000, refundId: 'r2', outcome: 'failed', events: {requested: at(180450)}},
    ];
    const report = buildPeriodicReport(summary, run, audit, settled);
    assert.equal(report.waves.length, 24);
    assert.equal(report.waves[12].planned, 100);
    assert.equal(report.waves[0].requestSpreadMs, 150);
    assert.equal(report.waves[0].firstDispatchLagMs, 300);
    assert.equal(report.waves[0].events.payment_receipt.count, 1);
    assert.equal(report.waves[0].incompleteBeforeBoundary, 6);
    assert.equal(report.waves.at(-1).boundaryOffsetMs, 1620000);
    assert.equal(report.refunds.planned, 238);
    assert.equal(report.refunds.plannedQuantity, 4522);
    assert.equal(report.integrity.passed, false);
});

test('reports comparable mixed polling and non-overlapping start-based purchase cohorts', () => {
    const audit = [purchase(179999, 900), purchase(180000, 10), purchase(239999, 30), purchase(900000, 200)];
    const report = buildPeriodicReport(summary, run, audit, settled);
    assert.equal(report.queue.mixed.completedPerSecond, 5);
    assert.equal(report.queue.mixed.p95Ms, 5);
    assert.equal(report.purchases.postRegularWave.confirmation.count, 2);
    assert.equal(report.purchases.postRegularWave.confirmation.p95Ms, 29);
    assert.equal(report.purchases.postLargeWave.confirmation.p99Ms, 200);
    const comparative = comparePeriodicReports(report, {...report, stage: 2, queue: {
        mixed: {...report.queue.mixed, p95Ms: 4},
    }});
    assert.equal(comparative.delta.stage2MinusStage1.queueMixedP95Ms, -1);
});

test('counts dispatched refunds whose final audit or availability observation went missing', () => {
    const audit = [
        {type: 'refund_sent', fixtureId: 0, scheduledAtMs: 180000, scheduledAt: at(180040), actualSendAt: at(180050)},
        {type: 'refund', fixtureId: 0, scheduledAtMs: 180000, scheduledAt: at(180040), outcome: 'incomplete',
            events: {accepted: at(180200)}},
        {type: 'refund_sent', fixtureId: 1, scheduledAtMs: 180000, actualSendAt: at(180500)},
        {type: 'refund_missed', fixtureId: 2, scheduledAtMs: 180000, reason: 'fixture_unavailable'},
    ];
    const report = buildPeriodicReport(summary, run, audit, null);
    assert.equal(report.waves[0].events.requested.count, 2);
    assert.equal(report.waves[0].firstDispatchLagMs, 10);
    assert.equal(report.waves[0].requestSpreadMs, 450);
    assert.equal(report.waves[0].outstandingRequestedBeforeBoundary, 2);
    assert.deepEqual(report.refunds.outcomes, {incomplete: 1, unobserved: 1, missed: 1});
    assert.equal(report.integrity.passed, null);
});

test('requires a usable Redis counter pair and marks a known Redis restart', () => {
    const start = {redis: ['run_id:redis1', 'cmdstat_zrank:calls=25']};
    const end = {redis: ['run_id:redis1', 'cmdstat_zrank:calls=30', 'cmdstat_evalsha:calls=12']};
    const report = buildPeriodicReport(summary, run, [], null, {start, end});
    assert.deepEqual(report.redisMixed.commands, {zrank: 5, eval: 0, evalsha: 12});
    const restarted = buildPeriodicReport(summary, run, [], null,
        {start, end: {redis: ['run_id:redis2', 'cmdstat_zrank:calls=40']}});
    assert.deepEqual(restarted.redisMixed.commands, {zrank: null, eval: null, evalsha: null});
});

test('reports separate fixture preparation once and includes its readiness in integrity', () => {
    const compactSummary = {...summary, refundWaves: [{scheduledAtMs: 180000, kind: 'regular', size: 1}]};
    const measured = [{type: 'refund', scheduledAtMs: 180000, refundId: 'r1', outcome: 'completed',
        events: {requested: at(180000), availability_updated: at(181500)}}];
    const prepared = [
        {type: 'purchase', journey: 'refund_prep', outcome: 'issued'},
        {type: 'refund_fixture', outcome: 'issued'},
    ];
    const completedRun = {...run, refundPreparation: {ready: true, issued: 1, expected: 1}};
    const report = buildPeriodicReport(compactSummary, completedRun, measured, settled, {}, [], undefined, prepared);
    assert.deepEqual(report.refunds.fixtures, {issued: 1});
    assert.deepEqual(report.refunds.preparation.purchaseOutcomes, {issued: 1});
    assert.equal(report.integrity.preparationReady, true);
    assert.equal(report.integrity.passed, true);
    const unready = {...completedRun, refundPreparation: {...completedRun.refundPreparation, ready: false}};
    assert.equal(buildPeriodicReport(compactSummary, unready, measured, settled, {}, [], undefined, prepared)
        .integrity.passed, false);
});
