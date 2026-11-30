import test from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { assessPilot, selectLevels } from '../levels.mjs';

const stable = { planned: 120000, sent: 114000, responses: 100000, serverErrors: 1000, payments: 324 };
const report = fileURLToPath(new URL('../stage2/Report.mjs', import.meta.url));

test('pilot accepts the inclusive throughput, error and payment boundaries', () => {
    assert.deepEqual(assessPilot(stable, 5000).failures, []);
    assert.deepEqual(assessPilot({ ...stable, payments: 396 }, 5000).failures, []);
});

test('pilot detects missing poll opportunities, excess server errors and insufficient payments', () => {
    const result = assessPilot({ ...stable, planned: 119999, sent: 113999, serverErrors: 1001, payments: 323 }, 5000);
    assert.deepEqual(result.failures, ['planned', 'sent', 'server-errors', 'payments']);
});

test('the adaptive pilot accepts both inclusive bounds for planned polling', () => {
    const minimum = assessPilot({ ...stable, planned: 50000, sent: 47500 }, 5000, true);
    assert.equal(minimum.passed, true);
    assert.deepEqual(minimum.expectedPollsRange, { min: 50000, max: 120000 });
    assert.equal(assessPilot(stable, 5000, true).passed, true);
});

test('the adaptive pilot rejects planned poll counts outside the eligible range', () => {
    for (const planned of [49999, 120001, 90000.5]) {
        assert.deepEqual(assessPilot({ ...stable, planned, sent: 120001 }, 5000, true).failures, ['planned']);
    }
});

test('the adaptive pilot requires at least 95 percent of its own planned polls', () => {
    assert.deepEqual(assessPilot({ ...stable, planned: 90000, sent: 85499 }, 5000, true).failures, ['sent']);
});

test('the adaptive pilot retains the HTTP and payment gates', () => {
    const result = assessPilot({ ...stable, planned: 90000, sent: 85500, serverErrors: 1001, payments: 397 }, 5000, true);
    assert.deepEqual(result.failures, ['server-errors', 'payments']);
});

function runReport(t, meta, summary, audit) {
    const directory = mkdtempSync(join(tmpdir(), 'pilot-levels-'));
    t.after(() => rmSync(directory, { recursive: true, force: true }));
    const save = (name, data) => writeFileSync(join(directory, name), JSON.stringify(data));
    save('run.json', { stage: 3, k6Exit: 0, integrityExit: 0, ...meta });
    save('summary.json', { low: 5000, planned: { stable: { queuePolls: 90000 } }, metrics: {
        'queue_poll_dispatched{phase:stable,scheduled_phase:stable}': { count: 85500 },
        'workload_http_responses{phase:stable}': { count: 100000 },
        'purchase_payment_submitted{phase:stable,journey:normal}': { count: 324 },
    }, ...summary });
    for (const phase of ['start', 'end']) save(`metrics-stable-${phase}.json`, { nodes: [], redis: [] });
    if (audit) writeFileSync(join(directory, 'audit.log'), audit.map(row => 'AUDIT ' + JSON.stringify(row)).join('\n'));
    return spawnSync(process.execPath, [report, 'run', directory], { encoding: 'utf8' });
}

test('the adaptive report assesses the planned opportunities in the summary', t => {
    const result = runReport(t, { adaptivePolling: true }, { adaptivePolling: true });
    assert.equal(result.status, 0, result.stderr);
    const assessment = JSON.parse(result.stdout);
    assert.equal(assessment.valid, true);
    assert.equal(assessment.adaptivePolling, true);
    assert.equal(assessment.dispatchRatePct, 95);
    assert.equal(assessment.missingStableDispatches, 4500);
});

test('burst assessment sums simultaneous POSTs across queue VUs on the pilot timeline', t => {
    const meta = {measurePollBurst:true, queueVus:2,
        plan:{windows:[{phase:'stable', startMs:200, endMs:500}]}};
    const rows = [[5, 0, 2, 0, 1], [1, 0, 3, 1, 1]].map((counts, vu) =>
        ({type:'queue_poll_buckets', vu, queueStartMs:12345, bucketMs:100, counts}));
    const result = runReport(t, meta, {measurePollBurst:true}, rows);
    assert.equal(result.status, 0, result.stderr);
    assert.deepEqual(JSON.parse(result.stdout).pollBurst,
        {bucketMs:100, queueVus:2, stablePeakPer100ms:5, activePeakPer100ms:6,
            stableTotal:8, activeTotal:14, covered:true});
});

test('the report rejects disagreement about the polling mode', t => {
    for (const [meta, summary] of [[{ adaptivePolling: true }, {}], [{}, { adaptivePolling: true }]]) {
        const result = runReport(t, meta, summary);
        assert.notEqual(result.status, 0);
        assert.match(result.stderr, /Adaptive polling mode differs/);
    }
});

test('selection keeps 5000 and 10000 when qualified', () => {
    assert.deepEqual(selectLevels([1000, 2500, 5000, 7500, 10000]), [5000, 10000]);
});

test('server hint pilot requires 11–120 opportunities per user and at least 95 percent dispatch', () => {
    const assess = (planned, sent) => assessPilot({...stable, planned, sent}, 5000, false, true);
    assert.deepEqual(assess(55000, 52250).expectedPollsRange, {min: 55000, max: 600000});
    assert.equal(assess(55000, 52250).passed, true);
    assert.equal(assess(600000, 570000).passed, true);
    assert.deepEqual(assess(55000, 52249).failures, ['sent']);
    assert.deepEqual(assess(54999, 52250).failures, ['planned']);
    assert.deepEqual(assess(600001, 570001).failures, ['planned']);
});

test('server hint reports retain policy, measurements and active expiry counts', t => {
    const result = runReport(t, {serverPollHints: true}, {serverPollHints: true});
    assert.equal(result.status, 0, result.stderr);
    const assessment = JSON.parse(result.stdout);
    assert.equal(assessment.valid, true);
    assert.equal(assessment.serverPollHints, true);
    assert.equal(assessment.serverPollHintUsage.applied, 0);
    assert.equal(assessment.activeWaiting.expired, 0);
});

test('server hint reports reject inconsistent or overlapping policy markers', t => {
    const inconsistent = runReport(t, {serverPollHints: true}, {});
    assert.notEqual(inconsistent.status, 0);
    assert.match(inconsistent.stderr, /Server poll hints mode differs/);
    const both = {serverPollHints: true, adaptivePolling: true};
    const overlapping = runReport(t, both, both);
    assert.notEqual(overlapping.status, 0);
    assert.match(overlapping.stderr, /mutually exclusive/);
});

test('selection uses the two highest qualified stages or defers the hour', () => {
    assert.deepEqual(selectLevels([1000, 2500, 5000]), [2500, 5000]);
    assert.deepEqual(selectLevels([1000]), []);
});
