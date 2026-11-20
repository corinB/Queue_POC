import { existsSync, readFileSync, readdirSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { distribution } from './analysis.mjs';

function outcomeCounts(rows) {
    const outcomes = {};
    for (const {outcome} of rows) outcomes[outcome] = (outcomes[outcome] ?? 0) + 1;
    return outcomes;
}

function completedRefunds(screening) {
    return (screening.refunds ?? []).filter(row =>
        row.approved && row.cancelled && row.sourceRestored && row.redisApplied);
}

function screeningStates(screenings) {
    return Object.fromEntries(Object.entries(screenings ?? {}).map(([role, screen]) => {
        const refunds = completedRefunds(screen);
        const {total, sold, available, held, issued, paying, pending, waiting} = screen;
        return [role, {total, sold, available, held, issued, paying, pending, waiting,
            refundCount: refunds.length, refundQuantity: refunds.reduce((sum, row) => sum + row.quantity, 0)}];
    }));
}

function refundEvents(rows) {
    return Object.fromEntries(['requested', 'accepted', 'approved', 'tickets_cancelled', 'stock_restored',
        'availability_updated'].map(name => {
        const observed = rows.filter(row => row.events?.[name]);
        const times = observed.map(row => row.events[name]).sort();
        return [name, {count: observed.length, firstAt: times[0] ?? null, lastAt: times.at(-1) ?? null,
            quantity: observed.reduce((sum, row) => sum + row.quantity, 0)}];
    }));
}

function windowProcesses(window, run, processes) {
    const start = (run.queueStartMs ?? Date.parse(run.launchedAt)) + window.startMs;
    const end = start + window.seconds * 1000;
    const samples = processes.samples.filter(sample => {
        const observed = Date.parse(sample.utc);
        return start <= observed && observed < end;
    });
    return Object.fromEntries(processes.apps.map(app => {
        const rows = samples.flatMap(sample => sample.processes
            .filter(process => process.pid === app.pid).map(process => ({...process, time: Date.parse(sample.utc)})));
        const first = rows[0];
        const last = rows.at(-1);
        const seconds = (last?.time - first?.time) / 1000;
        return [app.name, {
            samples: rows.length,
            cpuCores: seconds > 0 && Number.isFinite(last.cpuSeconds) && Number.isFinite(first.cpuSeconds)
                ? (last.cpuSeconds - first.cpuSeconds) / seconds : null,
            workingSetBytes: distribution(rows.map(row => row.workingSetBytes)),
            threads: distribution(rows.map(row => row.threads)),
        }];
    }));
}

function counterDelta(start, end) {
    return Number.isFinite(start) && Number.isFinite(end) && end >= start ? end - start : null;
}

function rankWork({start, end}) {
    const ordinary = (snapshot, metric) => new Map(snapshot.nodes.map(({port, samples}) => {
        const prefix = 'ticketing_admission_poll_' + metric + '_total{path="ordinary"} ';
        const line = samples.find(sample => sample.startsWith(prefix));
        return [port, line === undefined ? NaN : Number(line.slice(prefix.length))];
    }));
    const ordinaryDelta = metric => {
        const first = ordinary(start, metric);
        const last = ordinary(end, metric);
        const changes = Array.from(first, ([port, value]) => counterDelta(value, last.get(port)));
        return changes.length && changes.length === last.size && changes.every(Number.isFinite)
            ? changes.reduce((sum, value) => sum + value, 0) : null;
    };
    const redisCalls = (snapshot, command) => {
        const entry = snapshot.redis.find(row => row.startsWith('cmdstat_' + command + ':'));
        return entry ? Number(entry.match(/:calls=(\d+)/)?.[1]) : 0;
    };
    const ordinaryRankLookups = ordinaryDelta('rank_lookups');
    const ordinaryPolls = ordinaryDelta('operations');
    return {
        ordinaryRankLookups, ordinaryPolls,
        ordinaryRankLookupsPerPoll: ordinaryPolls > 0 && ordinaryRankLookups !== null
            ? ordinaryRankLookups / ordinaryPolls : null,
        redisCommands: Object.fromEntries(['zrank', 'eval', 'evalsha'].map(command =>
            [command, counterDelta(redisCalls(start, command), redisCalls(end, command))])),
    };
}

export function buildMainReport(summary, run, audit, checkpoints, settled, processes, counters = {}) {
    if (summary.mode !== 'main') throw new Error('60-minute k6 main summary required');
    const normalPurchases = audit.filter(row => row.type === 'purchase' && row.journey === 'normal');
    const refundPrep = audit.filter(row => row.type === 'purchase' && row.journey === 'refund_prep');
    const refunds = audit.filter(row => row.type === 'refund');
    const events = refundEvents(refunds);
    const count = (name, tags = '') => summary.metrics[name + (tags ? '{' + tags + '}' : '')]?.count ?? 0;
    const p95 = (name, tags) => summary.metrics[name + '{' + tags + '}']?.['p(95)'] ?? null;
    const observations = summary.windows.map(window => {
        const {phase, startMs, endMs} = window;
        const seconds = (endMs - startMs) / 1000;
        const phaseTag = 'phase:' + phase;
        const normalTag = phaseTag + ',journey:normal';
        const pollSent = count('queue_poll_sent', phaseTag);
        const pollCompleted = count('queue_poll_completed', phaseTag);
        const purchaseStarted = count('purchase_started', normalTag);
        const paymentSubmitted = count('purchase_payment_submitted', normalTag);
        const issued = count('purchase_issued', normalTag);
        return {
            ...window, seconds, plan: summary.planned[phase],
            pollSent, pollDispatched: count('queue_poll_dispatched', phaseTag + ',scheduled_phase:' + phase),
            pollCompleted, pollMissed: count('queue_poll_missed', phaseTag), pollSentPerSecond: pollSent / seconds,
            pollCompletedPerSecond: pollCompleted / seconds, pollP95Ms: p95('queue_poll_ms', phaseTag),
            responseCount: count('workload_http_responses', phaseTag), serverErrors: count('workload_http_5xx', phaseTag),
            transportErrors: count('workload_http_transport_errors', phaseTag),
            timeouts: count('workload_http_timeouts', phaseTag),
            clientConnectionRefusals: summary.metrics['workload_http_connection_refused{' + phaseTag + '}']?.count ?? null,
            purchaseStarted, paymentSubmitted, issued, failed: count('purchase_failed', normalTag),
            incomplete: count('purchase_incomplete', normalTag),
            purchaseStartedPerSecond: purchaseStarted / seconds, issuedPerSecond: issued / seconds,
            p95Ms: p95('purchase_confirm_ms', normalTag),
            outcomesByStartWindow: outcomeCounts(normalPurchases.filter(row => row.originPhase === phase)),
            ...(processes ? {processes: windowProcesses({...window, seconds}, run, processes)} : {}),
            ...(counters[phase] ? {rankWork: rankWork(counters[phase])} : {}),
        };
    });
    const low = observations.find(row => row.phase === 'low');
    const high = observations.find(row => row.phase === 'high');
    const highStart = checkpoints.find(row => row.at === (high?.startMs ?? 2400000) / 1000);
    const refundAtHigh = highStart?.screenings?.refund;
    const refundsPending = refundAtHigh && completedRefunds(refundAtHigh).length < events.requested.count;
    const refundsRecoveredBeforeHigh = refundAtHigh
        ? !refundsPending && [refundAtHigh.held, refundAtHigh.paying, refundAtHigh.pending].every(value => value === 0)
        : null;
    const purchaseStartsDeltaRatio = low?.purchaseStartedPerSecond > 0 && high
        ? high.purchaseStartedPerSecond / low.purchaseStartedPerSecond - 1 : null;
    return {
        id: summary.runId ?? run.runId, lowUsers: summary.low, highUsers: summary.high,
        durationMs: summary.actualDurationMs, directAvailability: summary.directAvailability ??
            audit.find(row => row.type === 'run_start')?.directAvailability ?? null,
        runTime: {start: run.launchedAt, stop: run.loadStoppedAt, k6Exit: run.k6Exit,
            integrityExit: run.integrityExit, stoppedFor: run.stoppedFor},
        observations,
        comparison: {
            purchaseStartsDeltaRatio,
            purchaseStartsComparable: purchaseStartsDeltaRatio === null ? null : Math.abs(purchaseStartsDeltaRatio) <= 0.10,
            refundsRecoveredBeforeHigh,
            pollP95DeltaMs: low?.pollP95Ms != null && high?.pollP95Ms != null ? high.pollP95Ms - low.pollP95Ms : null,
            purchaseP95DeltaMs: low?.p95Ms != null && high?.p95Ms != null ? high.p95Ms - low.p95Ms : null,
        },
        checkpoints: checkpoints.map(({at, startedAt, passed, errors, screenings}) =>
            ({at, timestamp: startedAt, passed, errors, screenings: screeningStates(screenings)})),
        finalScreenings: screeningStates(settled?.screenings),
        integrity: {passed: settled?.passed ?? null, errors: settled?.errors ?? [], auditViolations:
            audit.filter(row => row.type === 'invariant_violation').length},
        totals: {
            purchases: outcomeCounts(normalPurchases),
            plannedPurchases: observations.reduce((sum, row) => sum + (row.plan?.normalPurchases ?? 0), 0),
            droppedPurchaseIterations: summary.metrics['dropped_iterations{scenario:normal}']?.count ??
                summary.metrics.dropped_iterations?.count ?? 0,
            failedOrIncompleteByStep: outcomeCounts(normalPurchases.filter(row => row.outcome !== 'issued')
                .map(row => ({outcome: row.lastStep ?? 'unknown'}))),
            queueIncomplete: count('queue_incomplete'),
        },
        refunds: {
            planned: summary.refundTarget,
            prepared: outcomeCounts(refundPrep),
            quantityPrepared: refundPrep.filter(row => row.outcome === 'issued')
                .reduce((sum, row) => sum + row.issuedQuantity, 0),
            outcomes: outcomeCounts(refunds), events,
        },
    };
}

function json(path) {
    return JSON.parse(readFileSync(path, 'utf8').replace(/^\uFEFF/, ''));
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    const directory = process.argv[2];
    if (!directory) throw new Error('Usage: node MainReport.mjs <main run directory>');
    const summary = json(join(directory, 'summary.json'));
    const run = json(join(directory, 'run.json'));
    const log = join(directory, 'audit.log');
    const audit = existsSync(log) ? readFileSync(log, 'utf8').split(/\r?\n/).filter(line => line.startsWith('AUDIT {'))
        .map(line => JSON.parse(line.slice(6))) : [];
    const checkpoints = readdirSync(directory).filter(name => /^live-\d+\.json$/.test(name))
        .map(name => ({at: Number(name.slice(5, -5)), ...json(join(directory, name))}))
        .sort((left, right) => left.at - right.at);
    const settledPath = join(directory, 'settled.json');
    const processPath = join(directory, 'host-processes.jsonl');
    const processes = existsSync(processPath) ? {
        apps: json(join(directory, 'apps.json')),
        samples: readFileSync(processPath, 'utf8').split(/\r?\n/).filter(Boolean).map(line => JSON.parse(line)),
    } : undefined;
    const counters = Object.fromEntries(['low', 'high'].flatMap(phase => {
        const start = join(directory, 'metrics-' + phase + '-start.json');
        const end = join(directory, 'metrics-' + phase + '-end.json');
        return existsSync(start) && existsSync(end) ? [[phase, {start: json(start), end: json(end)}]] : [];
    }));
    console.log(JSON.stringify(buildMainReport(summary, run, audit, checkpoints,
        existsSync(settledPath) ? json(settledPath) : null, processes, counters), null, 2));
}
