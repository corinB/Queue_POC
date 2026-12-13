import test from 'node:test';
import assert from 'node:assert/strict';
import { buildMainReport } from '../stage2/MainReport.mjs';

test('compares completion-window latency and actual purchase arrivals between low and high', () => {
    const summary = {
        mode: 'main', low: 2500, high: 5000, actualDurationMs: 3600000,
        windows: [{phase: 'low', startMs: 600000, endMs: 1500000},
            {phase: 'high', startMs: 2400000, endMs: 3300000}],
        planned: {low: {queuePolls: 450000, normalPurchases: 2700}, high: {queuePolls: 900000, normalPurchases: 2700}},
        metrics: {
            'queue_poll_completed{phase:low}': {count: 449100},
            'queue_poll_ms{phase:low}': {'p(95)': 25},
            'purchase_confirm_ms{phase:low,journey:normal}': {'p(95)': 1500},
            'purchase_started{phase:low,journey:normal}': {count: 2700},
            'queue_poll_completed{phase:high}': {count: 899100},
            'queue_poll_ms{phase:high}': {'p(95)': 55},
            'purchase_confirm_ms{phase:high,journey:normal}': {'p(95)': 1700},
            'purchase_started{phase:high,journey:normal}': {count: 2400},
        },
    };
    const result = buildMainReport(summary, {k6Exit: 0, integrityExit: 0},
        [{type: 'purchase', journey: 'normal', originPhase: 'high', phase: 'drain', outcome: 'issued'}], [], {passed: true});
    assert.equal(result.observations[0].pollCompletedPerSecond, 499);
    assert.equal(result.observations[1].pollCompletedPerSecond, 999);
    assert.equal(result.observations[1].outcomesByStartWindow.issued, 1);
    assert.equal(result.comparison.pollP95DeltaMs, 30);
    assert.equal(result.comparison.purchaseP95DeltaMs, 200);
    assert.equal(result.comparison.purchaseStartsComparable, false);
    assert.equal(result.comparison.refundsRecoveredBeforeHigh, null);
});

test('separates time-bounded refund recovery from final settlement', () => {
    const summary = {
        mode: 'main', refundTarget: 100,
        windows: [], planned: {}, metrics: {},
    };
    const before = {available: 1881, paying: 1, pending: 1, held: 0, refunds: []};
    const after = {available: 1900, paying: 0, pending: 0, held: 0,
        refunds: [{quantity: 19, approved: true, cancelled: true, sourceRestored: true, redisApplied: true}]};
    const checkpoints = [{at: 2400, passed: true, screenings: {refund: before}}];
    const audit = [
        {type: 'purchase', journey: 'refund_prep', outcome: 'issued', issuedQuantity: 19},
        {type: 'refund', outcome: 'completed', quantity: 19,
            events: {requested: '2026-12-10T01:00:00.100Z', approved: '2026-12-10T01:00:02.000Z'}},
    ];
    const result = buildMainReport(summary, {k6Exit: 0, integrityExit: 0}, audit, checkpoints,
        {passed: true, screenings: {refund: after}});
    assert.equal(result.comparison.refundsRecoveredBeforeHigh, false);
    assert.equal(result.integrity.passed, true);
    assert.equal(result.refunds.planned, 100);
    assert.equal(result.refunds.events.requested.quantity, 19);
    assert.equal(result.refunds.events.approved.firstAt, '2026-12-10T01:00:02.000Z');
    assert.equal(result.finalScreenings.refund.refundQuantity, 19);
});

test('uses window deltas from both JVMs and Redis to report rank work', () => {
    const summary = {mode: 'main', windows: [{phase: 'low', startMs: 600000, endMs: 1500000}],
        planned: {}, metrics: {}};
    const snapshot = (ports, calls) => ({
        redis: ['cmdstat_zrank:calls=' + calls + ',usec=' + calls],
        nodes: ports.map(([port, lookups, polls]) => ({port, samples: [
            'ticketing_admission_poll_rank_lookups_total{path="ordinary"} ' + lookups,
            'ticketing_admission_poll_operations_total{path="ordinary"} ' + polls,
        ]})),
    });
    const counters = {low: {
        start: snapshot([[18181, 100, 100], [18182, 50, 50]], 351),
        end: snapshot([[18181, 125, 125], [18182, 75, 76]], 431),
    }};
    const report = buildMainReport(summary, {}, [], [], null, undefined, counters);
    assert.equal(report.observations[0].rankWork.ordinaryRankLookups, 50);
    assert.equal(report.observations[0].rankWork.ordinaryPolls, 51);
    assert.equal(report.observations[0].rankWork.ordinaryRankLookupsPerPoll, 50 / 51);
    assert.equal(report.observations[0].rankWork.redisCommands.zrank, 80);
});
