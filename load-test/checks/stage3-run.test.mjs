import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import test from 'node:test';

const runner = fileURLToPath(new URL('../Run.ps1', import.meta.url));
const report = fileURLToPath(new URL('../stage2/Report.mjs', import.meta.url));
const k3sRunner = fileURLToPath(new URL('../stage3/k3s/Invoke-Workload.ps1', import.meta.url));

test('the K3s runner limits adaptive polling to the pilot', () => {
    const result = spawnSync('pwsh', ['-NoProfile', '-File', k3sRunner, '-Mode', 'smoke', '-RunId', 'adaptive-smoke',
        '-Kubeconfig', 'unused', '-Namespace', 'ticketing-smoke', '-AdaptivePolling', '-PrepareOnly'],
    { encoding: 'utf8', timeout: 10_000 });
    assert.notEqual(result.status, 0);
    assert.match(result.stderr, /Adaptive polling requires pilot mode/);
});

for (const queueUsers of [2500, 5000, 7500, 10000]) {
    test(`the K3s runner prepares a ${queueUsers}-user pilot`, () => {
        const dir = mkdtempSync(join(tmpdir(), 'stage3-k3s-prepare-'));
        try {
            const result = spawnSync('pwsh', ['-NoProfile', '-File', k3sRunner, '-Mode', 'pilot',
                '-RunId', `prepare-${queueUsers}`, '-Kubeconfig', 'unused', '-Namespace', 'ticketing-pilot',
                '-WorkDirectory', join(dir, 'driver'), '-QueueUsers', String(queueUsers),
                '-ServerPollHints', '-MeasurePollBurst', '-PrepareOnly'], { encoding: 'utf8', timeout: 10_000 });
            assert.equal(result.status, 0, result.stderr);
        } finally {
            rmSync(dir, { recursive: true, force: true });
        }
    });
}

test('the K3s runner rejects an explicit population in smoke mode', () => {
    const result = spawnSync('pwsh', ['-NoProfile', '-File', k3sRunner, '-Mode', 'smoke', '-RunId', 'queue-smoke',
        '-Kubeconfig', 'unused', '-Namespace', 'ticketing-smoke', '-QueueUsers', '5000', '-PrepareOnly'],
    { encoding: 'utf8', timeout: 10_000 });
    assert.notEqual(result.status, 0);
    assert.match(result.stderr, /QueueUsers requires pilot mode/);
});

test('the K3s runner rejects unsupported pilot populations', () => {
    const result = spawnSync('pwsh', ['-NoProfile', '-File', k3sRunner, '-Mode', 'pilot', '-RunId', 'queue-pilot',
        '-Kubeconfig', 'unused', '-Namespace', 'ticketing-pilot', '-QueueUsers', '6000', '-PrepareOnly'],
    { encoding: 'utf8', timeout: 10_000 });
    assert.notEqual(result.status, 0);
    assert.match(result.stderr, /K3s pilot requires 2500, 5000, 7500, or 10000 queue users/);
});

test('the K3s runner prepares the endurance run and its end-to-end smoke', () => {
    const dir = mkdtempSync(join(tmpdir(), 'stage3-endurance-'));
    try {
        for (const smoke of [false, true]) {
            const result = spawnSync('pwsh', ['-NoProfile', '-File', k3sRunner, '-Mode', 'endurance',
                '-RunId', smoke ? 'endurance-smoke' : 'endurance-full', '-Kubeconfig', 'unused',
                '-Namespace', 'ticketing-pilot', '-WorkDirectory', join(dir, String(smoke)),
                '-PrepareOnly', ...(smoke ? ['-EnduranceSmoke'] : [])], { encoding: 'utf8', timeout: 10_000 });
            assert.equal(result.status, 0, result.stderr);
        }
    } finally {
        rmSync(dir, { recursive: true, force: true });
    }
});

test('the K3s runner rejects an endurance smoke flag in pilot mode', () => {
    const result = spawnSync('pwsh', ['-NoProfile', '-File', k3sRunner, '-Mode', 'pilot', '-EnduranceSmoke',
        '-RunId', 'wrong-endurance', '-Namespace', 'ticketing-pilot', '-Kubeconfig', 'unused', '-PrepareOnly'],
    { encoding: 'utf8', timeout: 10_000 });
    assert.notEqual(result.status, 0);
    assert.match(result.stderr, /EnduranceSmoke requires endurance mode/);
});

test('the Stage3 pilot entry rejects a population outside this comparison', () => {
    const result = spawnSync('pwsh', ['-NoProfile', '-File', runner, '-Stage3', '-Mode', 'pilot', '-QueueUsers', '7500'],
        { encoding: 'utf8', timeout: 10_000 });
    assert.notEqual(result.status, 0);
    assert.match(result.stderr, /Stage3 pilot requires 2500 or 5000 queue users/);
});

test('reports first submissions by event time, warmup carry-in and stable-origin outcomes separately', () => {
    const dir = mkdtempSync(join(tmpdir(), 'stage3-report-test-'));
    try {
        const save = (name, data) => writeFileSync(join(dir, name), JSON.stringify(data));
        save('run.json', { runId: 'pilot-example', stage: 3, cacheEnabled: false, k6Exit: 0, integrityExit: 0 });
        save('summary.json', { low: 2500, planned: { stable: { queuePolls: 60000 } }, metrics: {
            'queue_poll_dispatched{phase:stable,scheduled_phase:stable}': { count: 60000 },
            'workload_http_responses{phase:stable}': { count: 62000 },
            'purchase_payment_submitted{phase:stable,journey:normal}': { count: 397 },
        } });
        const events = [
            { originPhase: 'warmup', paymentSubmissionPhase: 'stable', outcome: 'issued' },
            { originPhase: 'stable', paymentSubmissionPhase: 'stable', outcome: 'issued' },
            { originPhase: 'stable', paymentSubmissionPhase: 'drain', outcome: 'issued' },
        ].map(data => ({ type: 'purchase', journey: 'normal', firstPaymentAt: '2026-12-10T00:00:00Z', ...data }));
        writeFileSync(join(dir, 'audit.log'), events.map(event => 'AUDIT ' + JSON.stringify(event)).join('\n'));
        for (const phase of ['start', 'end']) save(`metrics-stable-${phase}.json`, { nodes: [], redis: [] });

        const result = spawnSync(process.execPath, [report, 'run', dir], { encoding: 'utf8' });
        assert.equal(result.status, 0, result.stderr);
        const assessment = JSON.parse(readFileSync(join(dir, 'assessment.json'), 'utf8'));
        assert.equal(assessment.stage, 3);
        assert.equal(assessment.cacheEnabled, false);
        assert.equal(assessment.pilot.payments, 397);
        assert.equal(assessment.stableSubmissionsByOrigin.warmup, 1);
        assert.equal(assessment.stableSubmissionsByOrigin.stable, 1);
        assert.equal(assessment.stableOriginPurchases.issued, 2);
        assert.equal(assessment.valid, false);
    } finally {
        rmSync(dir, { recursive: true, force: true });
    }
});
