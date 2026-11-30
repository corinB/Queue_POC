import assert from 'node:assert/strict';
import test from 'node:test';
import {assessEndurance} from './Assess-Endurance.mjs';

const clock = 1_800_000_000_480;

function fixture(smoke = true) {
    const warmup = smoke ? 30_000 : 180_000;
    const stableEnd = smoke ? 75_000 : 3_780_000;
    const windows = [
        {phase:'warmup', startMs:0, endMs:warmup},
        {phase:'stable', startMs:warmup, endMs:stableEnd},
        {phase:'drain', startMs:stableEnd, endMs:stableEnd + 35_000},
    ];
    const run = {runId:'endurance-test', mode:'endurance', queueUsers:smoke ? 10 : 10_000, enduranceSmoke:smoke,
        adaptivePolling:true, queueStartMs:clock, stableStartMs:clock + warmup, stableEndMs:clock + stableEnd,
        drainEndMs:clock + stableEnd + 35_000, plan:{windows}, k6Exit:0, integrityExit:0};
    const regular = {size:6, kind:'regular'};
    const refundWaves = smoke ? [
        {...regular, scheduledAtMs:30_000}, {size:12, kind:'mass', scheduledAtMs:45_000},
        {...regular, scheduledAtMs:60_000},
    ] : [
        ...Array.from({length:59}, (_, index) => ({...regular, scheduledAtMs:240_000 + index * 60_000})),
        {scheduledAtMs:1_990_000, size:100, kind:'mass'},
    ].sort((a, b) => a.scheduledAtMs - b.scheduledAtMs);
    const planned = smoke ? 24 : 454;
    const issued = planned * 19;
    const payments = (stableEnd - warmup) / 1000 * 3;
    const summary = {runId:run.runId, mode:'endurance', durationMs:stableEnd + 35_000,
        low:run.queueUsers, high:run.queueUsers, enduranceSmoke:smoke, adaptivePolling:true, windows, refundWaves,
        refundTarget:planned, preIssuedFixtures:planned, planned:{stable:{queuePolls:4000, normalPurchases:payments}},
        metrics:{
            'queue_poll_dispatched{phase:stable,scheduled_phase:stable}':{count:3900},
            'queue_poll_completed{phase:stable}':{count:3800},
            'queue_poll_ms{phase:stable}':{'p(95)':28},
            'workload_http_responses{phase:stable}':{count:8000},
            'workload_http_5xx{phase:stable}':{count:20},
            'workload_http_transport_errors{phase:stable}':{count:5},
            'purchase_payment_submitted{phase:stable,journey:normal}':{count:payments},
        }};
    const audit = [];
    const refunds = [];
    for (const {scheduledAtMs, size} of refundWaves) {
        for (let index = 0; index < size; index++) {
            const fixtureId = refunds.length;
            const sentAt = clock + scheduledAtMs + index;
            const echo = {fixtureId, scheduledAtMs, reservationId:'r' + fixtureId, quantity:19};
            const refundId = 'f' + fixtureId;
            audit.push({type:'refund_sent', ...echo, scheduledAt:clock + scheduledAtMs, actualSendAt:sentAt},
                {type:'refund', ...echo, refundId, outcome:'completed', events:{requested:sentAt,
                    accepted:sentAt + 10, approved:sentAt + 100, tickets_cancelled:sentAt + 110,
                    stock_restored:sentAt + 120, availability_updated:sentAt + 130}});
            refunds.push({refundId, reservationId:echo.reservationId, quantity:19, approved:true, cancelled:true,
                sourceRestored:true, redisApplied:true, paymentReceiptStatus:'APPROVED', paymentConfirmedAt:sentAt + 90});
        }
    }
    const settled = {passed:true, screenings:{refund:{total:issued, issued:0, available:issued, paying:0,
        held:0, pending:0, sold:0, refunds}}};
    const drain = {runId:run.runId, targetMs:run.drainEndMs, observedMs:run.drainEndMs + 120, offsetMs:120,
        releasePending:0, preparationDue:0, screenings:['queueA', 'queueB', 'normalA', 'normalB', 'refund']
            .map(role => ({role, screeningId:role + '-id', checkout:0, held:0, waiting:0}))};
    return {run, summary, audit, settled, drain};
}

test('reconciles each smoke wave against exact refund and receipt evidence', () => {
    const result = assessEndurance(fixture());
    assert.equal(result.passed, true);
    assert.deepEqual(result.waves.map(row => row.sent), [6, 12, 6]);
    assert.deepEqual(result.waves.map(row => row.settledRefunds), [6, 12, 6]);
    assert.equal(result.waves[0].events.payment_receipt.count, 6);
    assert.equal(result.refunds.settledQuantity, 456);
    assert.equal(result.stable.transportErrors, 5);
    assert.equal(result.drain.passed, true);
});

test('rejects a duplicate dispatch and a request sent exactly at the five-second cutoff', () => {
    const input = fixture();
    input.audit[0].actualSendAt = clock + 35_000;
    input.audit.push({...input.audit[2]});
    const result = assessEndurance(input);
    assert.equal(result.passed, false);
    assert.deepEqual(result.waves[0].lateFixtureIds, [0]);
    assert.deepEqual(result.waves[0].duplicateDispatchFixtureIds, [1]);
});

test('judges dispatch against the actual refund scenario clock within one queue bucket', () => {
    const input = fixture();
    input.audit[0].scheduledAt -= 1;
    input.audit[0].actualSendAt -= 1;
    assert.equal(assessEndurance(input).passed, true);
    input.audit[0].scheduledAt -= 100;
    input.audit[0].actualSendAt -= 100;
    assert.ok(assessEndurance(input).waves[0].fixtures[0].issues.includes('wrong-clock'));
});

test('reports missing, foreign, and unreconciled refund records even when the total is present', () => {
    const input = fixture();
    input.audit[0].fixtureId = 24;
    input.settled.screenings.refund.refunds[1].redisApplied = false;
    input.settled.screenings.refund.refunds[2].reservationId = 'some-other-reservation';
    const result = assessEndurance(input);
    assert.equal(result.passed, false);
    assert.deepEqual(result.waves[0].missingFixtureIds, [0]);
    assert.deepEqual(result.unexpectedFixtureIds, [24]);
    assert.deepEqual(result.waves[0].unreconciledFixtureIds, [1, 2]);
});

test('checks stable dispatch, 5xx, and first-payment limits and retains the missing count', () => {
    const input = fixture(false);
    input.summary.metrics['queue_poll_dispatched{phase:stable,scheduled_phase:stable}'].count = 3799;
    input.summary.metrics['workload_http_5xx{phase:stable}'].count = 81;
    input.summary.metrics['purchase_payment_submitted{phase:stable,journey:normal}'].count = 9719;
    const result = assessEndurance(input);
    assert.equal(result.passed, false);
    assert.ok(result.failures.includes('dispatch'));
    assert.ok(result.failures.includes('server-errors'));
    assert.ok(result.failures.includes('payments'));
    assert.equal(result.stable.missingDispatches, 201);
    assert.equal(result.waves.length, 60);
    assert.equal(result.waves.find(wave => wave.kind === 'mass').scheduledAtMs, 1_990_000);
});

test('smoke allows admission and rejoin traffic to replace polls when the queue fits in available slots', () => {
    const input = fixture();
    input.summary.metrics['queue_poll_dispatched{phase:stable,scheduled_phase:stable}'].count = 30;
    input.summary.metrics['queue_poll_completed{phase:stable}'] = {count:30};
    assert.equal(assessEndurance(input).passed, true);
    input.summary.metrics['queue_poll_completed{phase:stable}'].count = 0;
    assert.ok(assessEndurance(input).failures.includes('dispatch'));
});

test('uses the aligned native histogram for five-minute p95 without averaging percentiles', () => {
    const input = fixture(false);
    const sample = (expression, at, value) => ({expression, data:{result:[{values:[[at / 1000, value]]}]}});
    const end = 1_800_000_481_000;
    input.monitoringWindows = {queries:[
        sample('sum(increase(k6_queue_poll_completed_total{phase="stable"}[5m]))', end, '12345'),
        sample('histogram_quantile(0.95, sum(rate(k6_queue_poll_ms_seconds{phase="stable"}[5m])))', end, '0.024'),
    ]};
    const result = assessEndurance(input);
    assert.equal(result.queueWindows.length, 12);
    assert.equal(result.queueWindows[0].completed, 12345);
    assert.equal(result.queueWindows[0].p95Ms, 24);
    assert.equal(result.queueWindows[1].p95Ms, null);
});

test('requires post-target Redis evidence for all five screening roles', () => {
    const invalidEvidence = [
        input => delete input.drain,
        input => { input.drain.screenings[4].role = 'queueA'; },
        input => { input.drain.observedMs = input.drain.targetMs - 1; input.drain.offsetMs = -1; },
        input => { input.drain.screenings[4].checkout = '0'; },
        input => { input.drain.releasePending = 1; },
    ];
    for (const change of invalidEvidence) {
        const input = fixture();
        change(input);
        const result = assessEndurance(input);
        assert.equal(result.passed, false);
        assert.ok(result.failures.includes('integrity'));
        assert.notEqual(result.drain?.passed, true);
    }
});
