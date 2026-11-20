import { existsSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { assessPilot } from '../levels.mjs';
import { distribution, experimentPlan, factorEffects, summarizeBurst } from './analysis.mjs';

function json(path) {
    return JSON.parse(readFileSync(path, 'utf8').replace(/^\uFEFF/, ''));
}

function metricDeltas(start, end) {
    const rows = new Map();
    for (const [index, snapshot] of [start, end].entries()) {
        for (const node of snapshot.nodes) {
            for (const sample of node.samples) {
                const match = /^ticketing_admission_(poll_rank_lookups_total|poll_operations_total)\{([^}]*)\} ([^ ]+)/.exec(sample);
                if (!match) continue;
                const path = /(?:^|,)path="([^"]+)"/.exec(match[2])?.[1];
                if (!path) continue;
                const key = node.port + '/' + path + '/' + match[1];
                const row = rows.get(key) ?? {port: node.port, path, metric: match[1], values: [0, 0]};
                row.values[index] = Number(match[3]);
                rows.set(key, row);
            }
        }
    }
    const paths = {};
    for (const {path, metric, values} of rows.values()) {
        const counts = paths[path] ??= {operations: 0, rankLookups: 0};
        if (values[1] < values[0]) throw new Error('Application metric reset during run');
        counts[metric === 'poll_operations_total' ? 'operations' : 'rankLookups'] += values[1] - values[0];
    }
    for (const counts of Object.values(paths)) {
        counts.rankLookupsPerOperation = counts.operations ? counts.rankLookups / counts.operations : null;
    }
    const redis = Object.fromEntries(['zrank', 'eval', 'evalsha'].flatMap(command => {
        const samples = [start, end].map(snapshot => snapshot.redis.find(line => line.startsWith('cmdstat_' + command + ':')));
        if (!samples[1]) return [];
        const fields = samples.map(sample => sample?.match(/calls=(\d+),usec=(\d+)/)?.slice(1).map(Number) ?? [0, 0]);
        return [[command, {calls: fields[1][0] - fields[0][0], microseconds: fields[1][1] - fields[0][1]}]];
    }));
    return {paths, redisInstanceCommandStats: redis};
}

function processUsage(run, meta) {
    const path = join(run, 'host-processes.jsonl');
    if (!existsSync(path)) return null;
    const apps = json(join(run, 'apps.json'));
    const samples = readFileSync(path, 'utf8').trim().split(/\r?\n/).filter(Boolean).map(line => JSON.parse(line));
    const stable = samples.filter(sample => {
        const time = Date.parse(sample.utc);
        return meta.stableStartMs <= time && time <= meta.stableEndMs;
    });
    return Object.fromEntries(apps.map(app => {
        const rows = stable.flatMap(sample => sample.processes.filter(process => process.pid === app.pid).map(process => ({
            ...process, at: Date.parse(sample.utc),
        })));
        const first = rows[0];
        const last = rows.at(-1);
        const seconds = (last?.at - first?.at) / 1000;
        return [app.name, {
            samples: rows.length,
            fromMs: first?.at ?? null,
            untilMs: last?.at ?? null,
            cpuSeconds: seconds > 0 ? last.cpuSeconds - first.cpuSeconds : null,
            averageCpuCores: seconds > 0 ? (last.cpuSeconds - first.cpuSeconds) / seconds : null,
            workingSetBytes: distribution(rows.map(row => row.workingSetBytes)),
        }];
    }));
}

function normalPurchases(run) {
    const path = join(run, 'audit.log');
    if (!existsSync(path)) return null;
    return readFileSync(path, 'utf8').split(/\r?\n/).filter(line => line.startsWith('AUDIT {') &&
        line.includes('"type":"purchase"')).map(line => JSON.parse(line.slice(6))).filter(event =>
        event.journey === 'normal');
}

function stablePurchaseCohort(purchases) {
    if (!purchases) return null;
    const starts = purchases.filter(event => event.originPhase === 'stable');
    const counts = {started: starts.length, paymentSubmitted: 0, issued: 0, failed: 0, incomplete: 0, issuedInDrain: 0};
    const delays = [];
    for (const event of starts) {
        if (event.firstPaymentAt) counts.paymentSubmitted++;
        counts[event.outcome]++;
        if (event.outcome === 'issued') {
            if (event.phase === 'drain') counts.issuedInDrain++;
            const delay = Date.parse(event.issuedAt) - Date.parse(event.firstPaymentAt);
            if (Number.isFinite(delay)) delays.push(delay);
        }
    }
    delays.sort((left, right) => left - right);
    return {...counts, confirmP95MsNearestRank: delays[Math.ceil(delays.length * 0.95) - 1] ?? null};
}

function pollBurst(run, meta) {
    const bucketMs = 100;
    const stable = meta.plan?.windows?.find(window => window.phase === 'stable');
    const path = join(run, 'audit.log');
    const rows = existsSync(path) ? readFileSync(path, 'utf8').split(/\r?\n/).filter(line =>
        line.startsWith('AUDIT ') && line.includes('"type":"queue_poll_buckets"')).map(line => JSON.parse(line.slice(6))) : [];
    const expectedBuckets = stable?.endMs / bucketMs;
    const covered = Number.isInteger(expectedBuckets) && Number.isInteger(stable?.startMs / bucketMs) &&
        rows.length > 0 && rows.length === meta.queueVus && new Set(rows.map(row => row.vu)).size === rows.length &&
        Number.isFinite(rows[0].queueStartMs) && rows.every(row => row.queueStartMs === rows[0].queueStartMs &&
            row.bucketMs === bucketMs && Array.isArray(row.counts) && row.counts.length === expectedBuckets &&
            row.counts.every(count => Number.isInteger(count) && count >= 0));
    if (!covered) return {bucketMs, queueVus:rows.length, covered};
    const counts = rows.reduce((sums, row) => sums.map((value, i) => value + row.counts[i]),
        Array(expectedBuckets).fill(0));
    const stableCounts = counts.slice(stable.startMs / bucketMs);
    return {bucketMs, queueVus:rows.length, covered, stablePeakPer100ms:Math.max(...stableCounts),
        activePeakPer100ms:Math.max(...counts), stableTotal:stableCounts.reduce((sum, count) => sum + count, 0),
        activeTotal:counts.reduce((sum, count) => sum + count, 0)};
}

function assess(run) {
    const meta = json(join(run, 'run.json'));
    const summary = json(join(run, 'summary.json'));
    const adaptivePolling = Boolean(meta.adaptivePolling);
    const serverPollHints = Boolean(meta.serverPollHints);
    const measurePollBurst = Boolean(meta.measurePollBurst);
    if (adaptivePolling !== Boolean(summary.adaptivePolling)) throw new Error('Adaptive polling mode differs between run.json and summary.json');
    if (serverPollHints !== Boolean(summary.serverPollHints)) throw new Error('Server poll hints mode differs between run.json and summary.json');
    if (adaptivePolling && serverPollHints) throw new Error('Adaptive polling and server poll hints are mutually exclusive');
    if (measurePollBurst !== Boolean(summary.measurePollBurst)) throw new Error('Poll burst measurement differs between run.json and summary.json');
    const metric = (name, tags, field = 'count') => summary.metrics[name + '{' + tags + '}']?.[field] ??
        (field === 'count' ? 0 : null);
    const queue = (name, field) => metric(name, 'phase:stable', field);
    const normal = (name, field) => metric(name, 'phase:stable,journey:normal', field);
    const planned = summary.planned.stable.queuePolls;
    const dispatched = metric('queue_poll_dispatched', 'phase:stable,scheduled_phase:stable');
    const pilot = assessPilot({planned, sent: dispatched, responses: queue('workload_http_responses'),
        serverErrors: queue('workload_http_5xx'), payments: normal('purchase_payment_submitted')}, summary.low,
        adaptivePolling, serverPollHints);
    const stability = metricDeltas(json(join(run, 'metrics-stable-start.json')), json(join(run, 'metrics-stable-end.json')));
    const processes = processUsage(run, meta);
    const purchases = normalPurchases(run);
    const settledPassed = meta.integrityExit === 0 && meta.k6Exit === 0 && !meta.stoppedFor;
    const nginxPath = join(run, 'nginx-stable-errors.json');
    const burstMeasurement = measurePollBurst ? pollBurst(run, meta) : undefined;
    const result = {
        ...(adaptivePolling ? {adaptivePolling} : {}),
        ...(serverPollHints ? {serverPollHints, serverPollHintUsage:{
            applied:queue('server_poll_hint_applied'),
            fallback:queue('server_poll_hint_fallback'),
            fallbackReasons:Object.fromEntries(['missing', 'invalid', 'stale', 'uncertain'].map(reason =>
                [reason, metric('server_poll_hint_fallback', 'phase:stable,hint_reason:' + reason)])),
            replays:queue('server_poll_replay'),
        }} : {}),
        ...(measurePollBurst ? {measurePollBurst, pollBurst:burstMeasurement} : {}),
        runId: meta.runId, cell: meta.cell, users: summary.low, stableSeconds: 120,
        stableStartMs: meta.stableStartMs, stableEndMs: meta.stableEndMs,
        pilot, settledPassed, valid: pilot.passed && settledPassed && (burstMeasurement?.covered ?? true),
        dispatchRatePct: planned ? 100 * dispatched / planned : null,
        missingStableDispatches: Math.max(0, planned - dispatched),
        queueP95Ms: queue('queue_poll_ms', 'p(95)'),
        queueCompleted: queue('queue_poll_completed'),
        queueCompletedPerSecond: queue('queue_poll_completed') / 120,
        queueMissed: queue('queue_poll_missed'), queueIncomplete: queue('queue_incomplete'),
        transportErrors: queue('workload_http_transport_errors'), timeouts: queue('workload_http_timeouts'),
        queuePollHttp: {
            responses: metric('workload_http_responses', 'phase:stable,route:queue_poll'),
            serverErrors: metric('workload_http_5xx', 'phase:stable,route:queue_poll'),
            transportErrors: metric('workload_http_transport_errors', 'phase:stable,route:queue_poll'),
            timeouts: metric('workload_http_timeouts', 'phase:stable,route:queue_poll'),
        },
        tcpConnectionRefused: queue('workload_http_connection_refused'),
        nginxUpstreamConnectionRefused: existsSync(nginxPath) ? json(nginxPath).upstreamConnectionRefused : null,
        purchaseP95Ms: normal('purchase_confirm_ms', 'p(95)'),
        purchaseIssued: normal('purchase_issued'), purchaseIncomplete: normal('purchase_incomplete'),
        purchaseFailed: normal('purchase_failed'), purchaseIssuedPerSecond: normal('purchase_issued') / 120,
        stableOriginPurchases: stablePurchaseCohort(purchases),
        purchasesInDrain: {
            issued: metric('purchase_issued', 'phase:drain,journey:normal'),
            failed: metric('purchase_failed', 'phase:drain,journey:normal'),
            incomplete: metric('purchase_incomplete', 'phase:drain,journey:normal'),
        },
        pollPaths: Object.fromEntries(['waiting', 'admission', 'readmitted', 'pending', 'ended', 'error'].map(path => [
            path, {completed: metric('queue_poll_completed', 'phase:stable,queue_path:' + path),
                p95Ms: metric('queue_poll_ms', 'phase:stable,queue_path:' + path, 'p(95)')},
        ])),
        ordinaryRankLookupsPerPoll: stability.paths.ordinary?.rankLookupsPerOperation ?? null,
        redisInstanceZrankCalls: stability.redisInstanceCommandStats.zrank?.calls ?? null,
        redisInstanceEvalCalls: stability.redisInstanceCommandStats.eval?.calls ?? null,
        redisInstanceEvalshaCalls: stability.redisInstanceCommandStats.evalsha?.calls ?? null,
        availabilityCpuCores: processes && ['ticket-availability-1', 'ticket-availability-2'].every(
            name => Number.isFinite(processes[name]?.averageCpuCores)) ?
            processes['ticket-availability-1'].averageCpuCores + processes['ticket-availability-2'].averageCpuCores : null,
        availabilityMeanWorkingSetBytes: processes && ['ticket-availability-1', 'ticket-availability-2'].every(
            name => Number.isFinite(processes[name]?.workingSetBytes.mean)) ?
            processes['ticket-availability-1'].workingSetBytes.mean + processes['ticket-availability-2'].workingSetBytes.mean : null,
        processes,
        ...stability,
    };
    if (meta.stage === 3) {
        result.activeWaiting = {ended:queue('active_waiting_end'), expired:queue('active_waiting_expired')};
        const submissions = purchases?.filter(event => event.firstPaymentAt && event.paymentSubmissionPhase === 'stable');
        result.stage = meta.stage;
        result.cacheEnabled = meta.cacheEnabled;
        result.diagnosticsEnabled = meta.diagnosticsEnabled ?? false;
        result.packetCaptureRequested = meta.packetCaptureRequested ?? false;
        if (result.diagnosticsEnabled) result.diagnosticsCovered = meta.diagnostics?.covered ?? false;
        result.stableSubmissionsByOrigin = submissions ? Object.fromEntries(['warmup', 'stable'].map(phase =>
            [phase, submissions.filter(event => event.originPhase === phase).length])) : null;
        result.batchOperations = stability.paths.batch?.operations ?? 0;
    }
    if (meta.burst) {
        const holders = json(join(run, 'burst-holders.json'));
        const trace = readFileSync(join(run, 'burst-events.jsonl'), 'utf8').trim();
        const requests = json(join(run, 'burst-requests.json'));
        const burst = summarizeBurst(trace ? trace.split(/\r?\n/).map(line => JSON.parse(line)) : [], holders);
        const sent = requests.requests.map(request => Date.parse(request.sentAt));
        burst.targetMs = requests.targetMs;
        burst.firstRequestLagMs = Math.min(...sent) - requests.targetMs;
        burst.requestSpreadMs = Math.max(...sent) - Math.min(...sent);
        burst.successfulResponses = requests.requests.filter(request => request.status >= 200 && request.status < 300).length;
        burst.windowEffectObserved = burst.multiAdmissionBatches > 0;
        burst.integrityPassed = burst.fixtureReleases === 10 && burst.fixtureReleasesRecorded === 10 &&
            burst.duplicates === 0 && burst.capacityViolations === 0 && burst.sequenceViolations === 0 && burst.fifoInversions === 0;
        result.burst = burst;
        result.valid &&= burst.integrityPassed;
    }
    writeFileSync(join(run, 'assessment.json'), JSON.stringify(result, null, 2));
    return result;
}

const [action, input] = process.argv.slice(2);
if (action === 'plan') {
    console.log(JSON.stringify(experimentPlan()));
} else if (action === 'run') {
    console.log(JSON.stringify(assess(input)));
} else if (action === 'matrix') {
    const manifest = json(input);
    const runs = manifest.map(run => {
        const path = join(run.directory, 'assessment.json');
        return {...run, assessment: existsSync(path) ? json(path) : null};
    });
    const metrics = ['dispatchRatePct', 'queueP95Ms', 'queueCompletedPerSecond', 'missingStableDispatches',
        'timeouts', 'tcpConnectionRefused', 'nginxUpstreamConnectionRefused', 'purchaseP95Ms', 'purchaseIssued', 'purchaseIncomplete',
        'purchaseIssuedPerSecond', 'ordinaryRankLookupsPerPoll', 'redisInstanceZrankCalls', 'redisInstanceEvalCalls',
        'redisInstanceEvalshaCalls', 'availabilityCpuCores', 'availabilityMeanWorkingSetBytes'];
    const levels = Object.fromEntries([2500, 5000].map(users => {
        const level = runs.filter(run => run.users === users && !run.burst);
        return [users, Object.fromEntries(metrics.map(metric => {
            const records = level.map(run => ({cell: run.cell, repeat: run.repeat,
                valid: run.assessment?.valid, value: run.assessment?.[metric]}));
            const cells = Object.fromEntries(['A', 'B', 'C', 'D'].map(cell => [cell, distribution(
                records.filter(record => record.cell === cell && record.valid && Number.isFinite(record.value)).map(record => record.value),
            )]));
            const effects = factorEffects(records);
            for (const effect of Object.values(effects)) {
                const spread = Math.max(...Object.values(cells).map(cell => cell.range ?? 0));
                effect.largerThanMaxCellRange = effect.repeats.length === 3 && Math.abs(effect.mean) > spread;
            }
            return [metric, {cells, effects}];
        }))];
    }));
    console.log(JSON.stringify({runs, levels}, null, 2));
} else throw new Error('Use plan, run, or matrix');
