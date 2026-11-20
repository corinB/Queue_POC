import {existsSync, readFileSync, readdirSync} from 'node:fs';
import {join, resolve} from 'node:path';
import {fileURLToPath} from 'node:url';
import {periodicRefundWaves} from '../k6/schedule.mjs';

const minute = 60_000;
const mixedStart = 3 * minute;
const mixedEnd = 27 * minute;
const refundQuantity = 19;
const eventNames = ['requested', 'accepted', 'approved', 'payment_receipt', 'tickets_cancelled',
    'stock_restored', 'availability_updated'];

function timestamp(value) {
    return typeof value === 'number' ? value : Date.parse(value);
}

function instant(value) {
    return Number.isFinite(value) ? new Date(value).toISOString() : null;
}

function difference(first, last) {
    return Number.isFinite(first) && Number.isFinite(last) ? last - first : null;
}

function counts(rows, field) {
    const result = {};
    for (const row of rows) {
        const key = row[field] ?? 'unknown';
        result[key] = (result[key] ?? 0) + 1;
    }
    return result;
}

function latencyStats(values) {
    const sorted = values.filter(Number.isFinite).sort((a, b) => a - b);
    function percentile(fraction) {
        if (!sorted.length) return null;
        const position = (sorted.length - 1) * fraction;
        const lower = Math.floor(position);
        return sorted[lower] + (sorted[Math.ceil(position)] - sorted[lower]) * (position - lower);
    }
    return {count: sorted.length, p95Ms: percentile(0.95), p99Ms: percentile(0.99)};
}

function purchaseStats(rows) {
    const issued = rows.filter(row => row.outcome === 'issued');
    return {
        started: rows.length,
        issued: issued.length,
        paid: rows.filter(row => row.firstPaymentAt).length,
        outcomes: counts(rows, 'outcome'),
        failedOrIncompleteByStep: counts(rows.filter(row => row.outcome !== 'issued'), 'lastStep'),
        confirmation: latencyStats(issued.map(row => timestamp(row.issuedAt) - timestamp(row.firstPaymentAt))),
    };
}

function mergeRefundAudit(audit) {
    const refunds = new Map();
    for (const row of audit) {
        if (!['refund', 'refund_missed', 'refund_sent'].includes(row.type)) continue;
        const id = row.fixtureId ?? row.reservationId ?? row.refundId ?? Symbol();
        const previous = refunds.get(id);
        const events = {...previous?.events, ...row.events};
        if (row.actualSendAt && !events.requested) events.requested = row.actualSendAt;
        const outcome = row.outcome ?? previous?.outcome ??
            (row.type === 'refund_missed' ? 'missed' : 'unobserved');
        refunds.set(id, {...previous, ...row, events, outcome});
    }
    return [...refunds.values()];
}

function summarizeWave({scheduledAtMs, size, kind}, index, boundaryOffsetMs, context) {
    const {clock, refunds, receipts, settledIds, purchases} = context;
    const scheduledAt = clock + scheduledAtMs;
    const boundary = clock + boundaryOffsetMs;
    const rows = refunds.filter(row => row.scheduledAtMs === scheduledAtMs);
    const byEvent = name => rows.flatMap(row => {
        const value = name === 'payment_receipt'
            ? receipts.get(row.refundId)?.paymentConfirmedAt : row.events[name];
        const at = timestamp(value);
        return Number.isFinite(at) ? [at] : [];
    }).sort((a, b) => a - b);
    const events = Object.fromEntries(eventNames.map(name => {
        const times = byEvent(name);
        return [name, {count: times.length, beforeBoundary: times.filter(time => time < boundary).length,
            firstAt: instant(times[0]), lastAt: instant(times.at(-1)),
            firstOffsetMs: difference(clock, times[0]), lastOffsetMs: difference(clock, times.at(-1))}];
    }));
    const requested = byEvent('requested');
    const dispatchLags = rows.map(row => difference(timestamp(row.scheduledAt ?? scheduledAt),
        timestamp(row.events.requested))).filter(Number.isFinite).sort((a, b) => a - b);
    const nextPurchases = purchases.filter(row => {
        const at = timestamp(row.startedAt);
        return scheduledAt <= at && at < boundary;
    });
    return {
        wave: index + 1, kind, planned: size, scheduledAtMs, scheduledAt: instant(scheduledAt), boundaryOffsetMs,
        firstDispatchLagMs: dispatchLags[0] ?? null,
        lastDispatchLagMs: dispatchLags.at(-1) ?? null,
        requestSpreadMs: difference(requested[0], requested.at(-1)),
        missingRequests: Math.max(0, size - requested.length),
        incompleteBeforeBoundary: Math.max(0, size - events.availability_updated.beforeBoundary),
        outstandingRequestedBeforeBoundary: Math.max(0, events.requested.beforeBoundary - events.availability_updated.beforeBoundary),
        outcomes: counts(rows, 'outcome'),
        settledRefunds: rows.filter(row => settledIds.has(row.refundId)).length,
        events, ordinaryPurchases: purchaseStats(nextPurchases),
    };
}

function queueStats(summary, duration) {
    return Object.fromEntries((summary.windows ?? [{phase: 'mixed', startMs: mixedStart, endMs: mixedEnd}])
        .map(({phase, startMs, endMs}) => {
            const seconds = (endMs - startMs) / 1000;
            const metric = name => summary.metrics[name + '{phase:' + phase + '}'];
            const completed = metric('queue_poll_completed')?.count ?? 0;
            return [phase === 'stable' ? 'mixed' : phase, {seconds, planned: summary.planned?.[phase]?.queuePolls ?? null,
                sent: metric('queue_poll_sent')?.count ?? 0, completed, missed: metric('queue_poll_missed')?.count ?? 0,
                completedPerSecond: seconds > 0 ? completed / seconds : null,
                p95Ms: metric('queue_poll_ms')?.['p(95)'] ?? null}];
        }).concat([['overall', {
            seconds: duration / 1000, completed: summary.metrics.queue_poll_completed?.count ?? 0,
            p95Ms: summary.metrics.queue_poll_ms?.['p(95)'] ?? null,
            completedPerSecond: duration > 0 ? (summary.metrics.queue_poll_completed?.count ?? 0) / (duration / 1000) : null,
            incomplete: summary.metrics.queue_incomplete?.count ?? 0,
        }]]));
}

function redisCounters(snapshots) {
    const {start, end} = snapshots;
    if (!Array.isArray(start?.redis) || !Array.isArray(end?.redis) ||
        !start.redis.some(line => line.startsWith('cmdstat_')) ||
        !end.redis.some(line => line.startsWith('cmdstat_'))) return null;
    const runId = snapshot => snapshot.redis.find(line => line.startsWith('run_id:'))?.trim();
    const startRunId = runId(start);
    const endRunId = runId(end);
    const sameRedis = startRunId && endRunId ? startRunId === endRunId : null;
    const calls = (snapshot, command) => {
        const line = snapshot.redis.find(value => value.startsWith('cmdstat_' + command + ':'));
        return line ? Number(line.match(/:calls=(\d+)/)?.[1]) : 0;
    };
    const changes = Object.fromEntries(['zrank', 'eval', 'evalsha'].map(command => {
        const delta = difference(calls(start, command), calls(end, command));
        return [command, sameRedis !== false && delta !== null && delta >= 0 ? delta : null];
    }));
    return {startAt: start.redisReceivedAt ?? start.startedAt, endAt: end.redisReceivedAt ?? end.startedAt,
        sameRedis, commands: changes};
}

function ordinaryRankWork({start, end}) {
    if (!start?.nodes?.length || start.nodes.length !== end?.nodes?.length) return null;
    function metric(snapshot, port, name) {
        const prefix = 'ticketing_admission_poll_' + name + '_total{path="ordinary"} ';
        const sample = snapshot.nodes.find(node => node.port === port)?.samples.find(line => line.startsWith(prefix));
        return sample === undefined ? NaN : Number(sample.slice(prefix.length));
    }
    function total(name) {
        const deltas = start.nodes.map(({port}) => difference(metric(start, port, name), metric(end, port, name)));
        return deltas.every(delta => delta !== null && delta >= 0) ? deltas.reduce((sum, delta) => sum + delta, 0) : null;
    }
    const operations = total('operations');
    const rankLookups = total('rank_lookups');
    if (operations === null && rankLookups === null) return null;
    return {operations, rankLookups, lookupsPerPoll: operations > 0 && rankLookups !== null ? rankLookups / operations : null};
}

function mixedProcessUsage(processes, startAt, endAt) {
    if (!processes) return null;
    const samples = processes.samples.filter(sample => {
        const at = timestamp(sample.utc);
        return startAt <= at && at < endAt;
    });
    return Object.fromEntries(processes.apps.map(({name, pid}) => {
        const rows = samples.flatMap(sample => sample.processes.filter(row => row.pid === pid)
            .map(row => ({...row, at: timestamp(sample.utc)}))).sort((a, b) => a.at - b.at);
        const first = rows[0];
        const last = rows.at(-1);
        const cpuSeconds = difference(first?.cpuSeconds, last?.cpuSeconds);
        const seconds = difference(first?.at, last?.at) / 1000;
        const memory = rows.map(row => row.workingSetBytes).filter(Number.isFinite);
        return [name, {samples: rows.length, cpuCores: cpuSeconds !== null && cpuSeconds >= 0 && seconds > 0
            ? cpuSeconds / seconds : null, peakWorkingSetBytes: memory.length ? Math.max(...memory) : null}];
    }));
}

function finalState(settled) {
    return Object.fromEntries(Object.entries(settled?.screenings ?? {}).map(([role, screen]) => {
        const {total, sold, available, held, issued, paying, pending, waiting, duplicateSales, duplicateTickets,
            duplicateAdmissions, admissionMismatches, issuanceMismatches} = screen;
        return [role, {total, sold, available, held, issued, paying, pending, waiting, duplicateSales, duplicateTickets,
            duplicateAdmissions, admissionMismatches, issuanceMismatches}];
    }));
}

export function buildPeriodicReport(summary, run, audit, settled, snapshots = {}, checkpoints = [], processes, prepAudit = []) {
    if (summary.mode !== 'periodic') throw new Error('Periodic k6 summary required');
    const clock = run.queueStartMs ?? audit.find(row => row.type === 'stage2_clock')?.queueStartMs;
    if (!Number.isFinite(clock)) throw new Error('Periodic queue start clock required');
    const schedule = summary.refundWaves ?? periodicRefundWaves(summary.periodicSmoke);
    const duration = summary.durationMs ?? 30 * minute;
    const mixed = summary.windows?.find(window => ['mixed', 'stable'].includes(window.phase));
    const loadStart = mixed?.startMs ?? mixedStart;
    const loadEnd = mixed?.endMs ?? mixedEnd;
    const purchases = audit.filter(row => row.type === 'purchase' && row.journey === 'normal');
    const prepPurchases = (prepAudit.length ? prepAudit : audit).filter(row =>
        row.type === 'purchase' && row.journey === 'refund_prep');
    const fixtureRows = prepAudit.filter(row => row.type === 'refund_fixture');
    const fixtures = counts(fixtureRows.length ? fixtureRows : prepPurchases, 'outcome');
    const preparation = run.refundPreparation;
    const preparationReady = preparation ? preparation.ready === true : null;
    const refunds = mergeRefundAudit(audit);
    const storedRefunds = settled?.screenings?.refund?.refunds ?? [];
    const settledRefunds = storedRefunds.filter(row =>
        row.approved && row.cancelled && row.sourceRestored && row.redisApplied);
    const receipts = new Map(storedRefunds.filter(row => row.paymentReceiptStatus === 'APPROVED' &&
        Number.isFinite(timestamp(row.paymentConfirmedAt))).map(row => [row.refundId, row]));
    const settledIds = new Set(settledRefunds.map(row => row.refundId));
    const context = {clock, refunds, receipts, settledIds, purchases};
    const waves = schedule.map((wave, index) => summarizeWave(wave, index,
        schedule[index + 1]?.scheduledAtMs ?? loadEnd, context));
    const cohort = kind => purchases.filter(row => {
        const offset = timestamp(row.startedAt) - clock;
        return waves.some(wave => wave.kind === kind && offset >= wave.scheduledAtMs && offset < wave.boundaryOffsetMs);
    });
    const planned = schedule.reduce((sum, wave) => sum + wave.size, 0);
    const settledQuantity = settledRefunds.reduce((sum, row) => sum + row.quantity, 0);
    const prepAuditViolations = prepAudit.filter(row => row.type === 'invariant_violation').length;
    const auditViolations = audit.filter(row => row.type === 'invariant_violation').length;
    const refundReconciled = settled ? settledRefunds.length === planned && settledQuantity === planned * refundQuantity &&
        waves.every(wave => wave.settledRefunds === wave.planned) : null;
    const receiptReconciled = settled ? receipts.size === planned &&
        waves.every(wave => wave.events.payment_receipt.count === wave.planned) : null;
    const passed = settled ? settled.passed === true && !auditViolations && !prepAuditViolations &&
        preparationReady !== false && refundReconciled && receiptReconciled &&
        checkpoints.every(checkpoint => checkpoint.passed === true) : null;
    const mixedPurchases = purchaseStats(purchases.filter(row => {
        const offset = timestamp(row.startedAt) - clock;
        return loadStart <= offset && offset < loadEnd;
    }));
    mixedPurchases.startedPerSecond = mixedPurchases.started / ((loadEnd - loadStart) / 1000);
    mixedPurchases.issuedPerSecondByStart = mixedPurchases.issued / ((loadEnd - loadStart) / 1000);
    return {
        id: summary.runId ?? run.runId, stage: run.stage, cell: run.cell, durationMs: duration,
        actualDurationMs: summary.actualDurationMs, clock,
        runTime: {start: run.launchedAt, stop: run.loadStoppedAt, k6Exit: run.k6Exit, integrityExit: run.integrityExit},
        workload: {queueUsers: run.queueUsers ?? summary.high, queueVus: run.queueVus ?? summary.queueVus,
            plannedPurchases: Object.values(summary.planned ?? {}).reduce((sum, phase) =>
                sum + (phase.normalPurchases ?? 0), 0), schedule},
        purchases: {overall: purchaseStats(purchases), mixed: mixedPurchases, postRegularWave: purchaseStats(cohort('regular')),
            postLargeWave: purchaseStats(cohort('mass')),
            dropped: summary.metrics['dropped_iterations{scenario:normal}']?.count ??
                summary.metrics.dropped_iterations?.count ?? 0},
        queue: queueStats(summary, duration),
        refunds: {planned, plannedQuantity: planned * refundQuantity, fixtures,
            preparation: preparation || prepAudit.length ? {...preparation, purchaseOutcomes: counts(prepPurchases, 'outcome')} : null,
            outcomes: counts(refunds, 'outcome'), settled: settledRefunds.length, settledQuantity,
            receipts: receipts.size},
        waves, checkpoints, finalScreenings: finalState(settled),
        integrity: {passed, settledPassed: settled?.passed ?? null, refundReconciled, receiptReconciled,
            preparationReady, auditViolations, prepAuditViolations,
            errors: settled?.errors ?? []},
        redisMixed: redisCounters(snapshots),
        ordinaryRankWorkMixed: ordinaryRankWork(snapshots),
        hostProcessesMixed: mixedProcessUsage(processes, clock + loadStart, clock + loadEnd),
    };
}

export function comparePeriodicReports(stage1, stage2) {
    if (stage1.stage !== 1 || stage2.stage !== 2) throw new Error('Stage 1 and Stage 2 directories required in that order');
    const measurements = report => ({
        queueMixedP95Ms: report.queue.mixed?.p95Ms,
        queueMixedCompletedPerSecond: report.queue.mixed?.completedPerSecond,
        purchaseMixedStartedPerSecond: report.purchases.mixed.startedPerSecond,
        purchaseMixedIssuedPerSecondByStart: report.purchases.mixed.issuedPerSecondByStart,
        redisMixedZrankCalls: report.redisMixed?.commands.zrank,
        redisMixedEvalCalls: report.redisMixed?.commands.eval,
        redisMixedEvalshaCalls: report.redisMixed?.commands.evalsha,
        ...Object.fromEntries(Object.entries(report.purchases).filter(([, group]) => group.confirmation)
            .flatMap(([name, group]) => [['purchaseP95Ms.' + name, group.confirmation.p95Ms],
                ['purchaseP99Ms.' + name, group.confirmation.p99Ms]])),
        refundIncompleteAtBoundary: report.waves.reduce((sum, wave) => sum + wave.incompleteBeforeBoundary, 0),
    });
    const before = measurements(stage1);
    const after = measurements(stage2);
    return {
        samePlannedWorkload: JSON.stringify(stage1.workload) === JSON.stringify(stage2.workload),
        bothSettled: stage1.integrity.passed === true && stage2.integrity.passed === true,
        delta: {stage2MinusStage1: Object.fromEntries(Object.keys(before).map(name =>
            [name, difference(before[name], after[name])]))},
        stage1, stage2,
    };
}

function json(path) {
    return JSON.parse(readFileSync(path, 'utf8').replace(/^\uFEFF/, ''));
}

function readAudit(path) {
    return readFileSync(path, 'utf8').replace(/^\uFEFF/, '').split(/\r?\n/)
        .filter(line => line.startsWith('AUDIT {')).map(line => JSON.parse(line.slice(6)));
}

function readReport(directory) {
    const optionalFile = name => {
        const path = join(directory, name);
        return existsSync(path) ? json(path) : null;
    };
    const audit = readAudit(join(directory, 'audit.log'));
    const prepAuditPath = join(directory, 'prep-audit.log');
    const prepAudit = existsSync(prepAuditPath) ? readAudit(prepAuditPath) : [];
    const checkpoints = readdirSync(directory).filter(name => /^live-\d+\.json$/.test(name)).map(name => {
        const {passed, errors, startedAt} = optionalFile(name);
        return {offsetSeconds: Number(name.slice(5, -5)), startedAt, passed, errors};
    }).sort((first, last) => first.offsetSeconds - last.offsetSeconds);
    const run = json(join(directory, 'run.json'));
    const apps = optionalFile('apps.json');
    const processPath = join(directory, 'host-processes.jsonl');
    const processes = apps && existsSync(processPath) ? {
        apps: [...apps, {pid: run.k6Pid, name: 'k6'}],
        samples: readFileSync(processPath, 'utf8').replace(/^\uFEFF/, '').split(/\r?\n/).filter(Boolean).map(JSON.parse),
    } : undefined;
    return buildPeriodicReport(json(join(directory, 'summary.json')), run,
        audit, optionalFile('settled.json'),
        {start: optionalFile('metrics-mixed-start.json'), end: optionalFile('metrics-mixed-end.json')},
        checkpoints, processes, prepAudit);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    const [, , first, second] = process.argv;
    if (!first) throw new Error('Usage: node Report.mjs <run-directory> [<stage2-run-directory>]');
    const report = readReport(first);
    console.log(JSON.stringify(second ? comparePeriodicReports(report, readReport(second)) : report, null, 2));
}
