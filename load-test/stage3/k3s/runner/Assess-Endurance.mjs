import {existsSync, readFileSync, readdirSync} from 'node:fs';
import {join, resolve} from 'node:path';
import {fileURLToPath} from 'node:url';
import {periodicRefundWaves, QUEUE_BUCKET_MS, QUEUE_CYCLE_MS, refundSlots} from '../../../k6/schedule.mjs';
import {buildPeriodicReport} from '../../../periodic/Report.mjs';

const refundQuantity = 19;
const fiveMinutes = 300_000;
const screeningRoles = ['queueA', 'queueB', 'normalA', 'normalB', 'refund'];

const timestamp = value => typeof value === 'number' ? value : Date.parse(value);
const instant = value => Number.isFinite(value) ? new Date(value).toISOString() : null;
const count = (metrics, name) => metrics[name]?.count ?? 0;

function group(rows, key) {
    const result = new Map();
    for (const row of rows) {
        const value = row[key];
        if (!result.has(value)) result.set(value, []);
        result.get(value).push(row);
    }
    return result;
}

function refundEvidence(wave, slots, audit, refunds, clock, runId) {
    const start = clock + wave.scheduledAtMs;
    const end = start + QUEUE_CYCLE_MS;
    const fixtures = slots.map(({id}) => {
        const rows = audit.get(id) ?? [];
        const sends = rows.filter(row => row.type === 'refund_sent');
        const results = rows.filter(row => row.type === 'refund');
        const send = sends[0];
        const outcome = results[0];
        const receiptRows = refunds.get(outcome?.refundId) ?? [];
        const receipt = receiptRows[0];
        const sentAt = timestamp(send?.actualSendAt);
        const scheduledAt = timestamp(send?.scheduledAt);
        const matchingClock = Math.abs(scheduledAt - start) <= QUEUE_BUCKET_MS;
        const sentOnTime = matchingClock && scheduledAt <= sentAt && sentAt < scheduledAt + QUEUE_CYCLE_MS;
        const identityMatches = Boolean(outcome?.reservationId) && outcome.reservationId === receipt?.reservationId &&
            (!send || (send.reservationId === outcome.reservationId &&
                (!send.buyerId || send.buyerId === runId + '-refund_prep-' + id)));
        const reconciled = results.length === 1 && receiptRows.length === 1 &&
            identityMatches && receipt.approved && receipt.cancelled && receipt.sourceRestored && receipt.redisApplied &&
            receipt.quantity === refundQuantity && receipt.paymentReceiptStatus === 'APPROVED' &&
            Number.isFinite(timestamp(receipt.paymentConfirmedAt));
        const issues = [];
        if (!sends.length) issues.push('not-sent');
        if (sends.length > 1) issues.push('duplicate-send');
        if (send && !matchingClock) issues.push('wrong-clock');
        if (send && matchingClock && !sentOnTime) issues.push('outside-window');
        if (rows.some(row => row.scheduledAtMs !== wave.scheduledAtMs)) issues.push('wrong-wave');
        const misses = rows.filter(row => row.type === 'refund_missed').map(row => row.reason ?? 'unknown');
        if (misses.length) issues.push('miss-recorded');
        if (!reconciled) issues.push('unreconciled');
        return {fixtureId:id, reservationId:send?.reservationId ?? outcome?.reservationId ?? null,
            refundId:outcome?.refundId ?? null, sends:sends.length, sentAt:instant(sentAt), sentOnTime,
            scheduledAt:instant(scheduledAt),
            dispatchLagMs:Number.isFinite(sentAt) && matchingClock ? sentAt - scheduledAt : null,
            outcome:outcome?.outcome ?? null, observed:outcome?.events ?? {}, misses,
            paymentConfirmedAt:receipt?.paymentConfirmedAt ?? null, reconciled, issues};
    });
    const withIssue = issue => fixtures.filter(row => row.issues.includes(issue)).map(row => row.fixtureId);
    return {...wave, dispatchClosesAt:instant(end), sent:fixtures.filter(row => row.sends > 0).length,
        sentOnTime:fixtures.filter(row => row.sentOnTime).length,
        cancellationObserved:fixtures.filter(row => row.observed.tickets_cancelled).length,
        missingFixtureIds:withIssue('not-sent'), lateFixtureIds:withIssue('outside-window'),
        duplicateDispatchFixtureIds:withIssue('duplicate-send'), unreconciledFixtureIds:withIssue('unreconciled'),
        settledRefunds:fixtures.filter(row => row.reconciled).length,
        passed:fixtures.every(row => row.issues.length === 0), fixtures};
}

function querySeries(capture, metric, range) {
    const suffix = '[' + range + ']';
    const query = capture?.queries?.find(row => row.expression.includes(metric + '{') &&
        row.expression.includes(suffix));
    const results = query?.data?.result ?? [];
    const series = results.find(row => row.metric?.phase === 'stable') ??
        results.find(row => !row.metric?.phase);
    return (series?.values ?? []).flatMap(([time, value]) => {
        const sample = {time:Number(time) * 1000, value:Number(value)};
        return Number.isFinite(sample.time) && Number.isFinite(sample.value) ? [sample] : [];
    });
}

function summarizeQueueWindows(run, monitoringWindows, monitoringRanges) {
    const metrics = {planned:'queue_poll_planned_total', sent:'queue_poll_sent_total',
        dispatched:'queue_poll_dispatched_total', completed:'queue_poll_completed_total',
        missed:'queue_poll_missed_total', waitingExpired:'active_waiting_expired_total',
        responses:'workload_http_responses_total', serverErrors:'workload_http_5xx_total',
        transportErrors:'workload_http_transport_errors_total', p95Ms:'queue_poll_ms_seconds'};
    const fiveMinuteSeries = Object.fromEntries(Object.entries(metrics).map(([name, metric]) =>
        [name, querySeries(monitoringWindows, 'k6_' + metric, '5m')]));
    const latencySamples = querySeries(monitoringRanges, 'k6_queue_poll_ms_seconds', '30s');
    const completedSamples = querySeries(monitoringRanges, 'k6_queue_poll_completed_total', '30s');
    const result = [];
    for (let from = run.stableStartMs; from < run.stableEndMs; from += fiveMinutes) {
        const to = Math.min(from + fiveMinutes, run.stableEndMs);
        const window = {from:instant(from), to:instant(to), seconds:(to - from) / 1000};
        for (const [name, samples] of Object.entries(fiveMinuteSeries)) {
            const sample = to - from === fiveMinutes ? samples.find(row => Math.abs(row.time - to) < 1000) : undefined;
            window[name] = sample === undefined ? null : name === 'p95Ms' ? sample.value * 1000 : sample.value;
        }
        const inWindow = samples => samples.filter(row => from <= row.time && row.time < to).map(row => row.value);
        const p95 = inWindow(latencySamples);
        const completedRate = inWindow(completedSamples);
        window.sampled30s = {
            latencySamples:p95.length, maxP95Ms:p95.length ? Math.max(...p95) * 1000 : null,
            completedRateSamples:completedRate.length,
            minCompletedPerSecond:completedRate.length ? Math.min(...completedRate) : null,
        };
        result.push(window);
    }
    return result;
}

function assessDrain(drain, run) {
    if (!drain) return {passed:false, missing:true};
    const roles = new Set(drain.screenings?.map(screen => screen.role));
    const passed = drain.runId === run.runId && drain.targetMs === run.drainEndMs &&
        Number.isFinite(drain.observedMs) && drain.observedMs >= drain.targetMs &&
        drain.offsetMs === drain.observedMs - drain.targetMs && drain.releasePending === 0 &&
        drain.preparationDue === 0 && drain.screenings?.length === screeningRoles.length &&
        screeningRoles.every(role => roles.has(role)) &&
        drain.screenings.every(screen => screen.checkout === 0 && screen.held === 0 && screen.waiting === 0);
    return {...drain, passed};
}

export function assessEndurance({run, summary, audit, settled, prepSettled, prepAudit = [], checkpoints = [],
    drain, monitoringWindows, monitoringRanges}) {
    if (run.mode !== 'endurance' || summary.mode !== 'endurance') throw new Error('Endurance run and summary required');
    const smoke = Boolean(run.enduranceSmoke);
    const expectedWarmup = smoke ? 30_000 : 180_000;
    const expectedStable = smoke ? 45_000 : 3_600_000;
    const users = smoke ? 10 : 10_000;
    const clock = run.queueStartMs;
    if (!Number.isFinite(clock)) throw new Error('Endurance queue start clock required');

    const schedule = periodicRefundWaves(smoke, 'endurance');
    const slots = refundSlots('endurance', 0, 1, smoke);
    const expectedSlotsByWave = group(slots, 'refundAt');
    const expectedFixtureIds = new Set(slots.map(slot => slot.id));
    const auditByFixture = group(audit.filter(row => ['refund', 'refund_sent', 'refund_missed'].includes(row.type)),
        'fixtureId');
    const storedRefunds = settled.screenings?.refund?.refunds ?? [];
    const storedRefundsById = group(storedRefunds, 'refundId');
    const unsupportedFixtures = [...auditByFixture.keys()].filter(id => !expectedFixtureIds.has(id));
    const report = buildPeriodicReport({...summary, mode:'periodic', refundWaves:schedule},
        run, audit, settled, {}, checkpoints, undefined, prepAudit);
    const waves = report.waves.map(wave =>
        refundEvidence(wave, expectedSlotsByWave.get(wave.scheduledAtMs) ?? [], auditByFixture, storedRefundsById,
            clock, run.runId));
    const fixtures = waves.flatMap(wave => wave.fixtures);
    const uniqueRefundIds = new Set(fixtures.map(row => row.refundId).filter(Boolean));
    const uniqueReservationIds = new Set(fixtures.map(row => row.reservationId).filter(Boolean));
    const expectedQuantity = slots.length * refundQuantity;
    const refundScreen = settled.screenings?.refund;
    const prepPassed = prepSettled === undefined || prepSettled.passed === true &&
        prepSettled.screenings?.refund?.issued === expectedQuantity;
    const drainResult = assessDrain(drain, run);
    const metrics = summary.metrics;
    const stableCount = name => count(metrics, name + '{phase:stable}');
    const normalCount = name => count(metrics, name + '{phase:stable,journey:normal}');
    const planned = summary.planned?.stable?.queuePolls;
    const dispatched = count(metrics, 'queue_poll_dispatched{phase:stable,scheduled_phase:stable}');
    const responses = stableCount('workload_http_responses');
    const serverErrors = stableCount('workload_http_5xx');
    const payments = normalCount('purchase_payment_submitted');
    const paymentTarget = expectedStable / 1000 * 3;
    const stable = {
        seconds:expectedStable / 1000, planned:planned ?? null, dispatched,
        sent:stableCount('queue_poll_sent'), completed:stableCount('queue_poll_completed'),
        missed:stableCount('queue_poll_missed'), missingDispatches:planned ? Math.max(0, planned - dispatched) : null,
        dispatchRatePct:planned ? dispatched / planned * 100 : null,
        queueP95Ms:metrics['queue_poll_ms{phase:stable}']?.['p(95)'] ?? null,
        observedWaitingExpired:stableCount('active_waiting_expired'),
        responses, serverErrors, serverErrorRatePct:responses ? serverErrors / responses * 100 : null,
        transportErrors:stableCount('workload_http_transport_errors'),
        timeouts:stableCount('workload_http_timeouts'),
        refused:stableCount('workload_http_connection_refused'),
        payments, paymentTarget, purchaseStarts:normalCount('purchase_started'),
        purchaseIssued:normalCount('purchase_issued'), purchaseFailed:normalCount('purchase_failed'),
        purchaseIncomplete:normalCount('purchase_incomplete'),
        purchaseP95Ms:metrics['purchase_confirm_ms{phase:stable,journey:normal}']?.['p(95)'] ?? null,
    };
    const stableWindow = summary.windows?.find(window => window.phase === 'stable');
    const scheduleMatches = summary.refundWaves?.length === schedule.length && schedule.every((wave, index) =>
        ['scheduledAtMs', 'size', 'kind'].every(key => wave[key] === summary.refundWaves[index]?.[key]));
    const runMatches = run.runId === summary.runId && run.queueUsers === users &&
        summary.low === users && summary.high === users && run.adaptivePolling === true &&
        summary.adaptivePolling === true && !run.serverPollHints && !summary.serverPollHints &&
        Boolean(summary.enduranceSmoke ?? summary.periodicSmoke) === smoke &&
        run.stableStartMs === clock + expectedWarmup &&
        run.stableEndMs === run.stableStartMs + expectedStable && run.drainEndMs === run.stableEndMs + 35_000 &&
        stableWindow?.startMs === expectedWarmup && stableWindow?.endMs === expectedWarmup + expectedStable &&
        summary.durationMs === expectedWarmup + expectedStable + 35_000 && scheduleMatches &&
        summary.refundTarget === slots.length && summary.preIssuedFixtures === slots.length;
    const failures = [];
    if (!runMatches) failures.push('workload');
    const dispatchPassed = smoke ? dispatched > 0 && stable.completed > 0
        : Number.isInteger(planned) && planned > 0 && dispatched >= planned * 0.95;
    if (!dispatchPassed) failures.push('dispatch');
    if (responses <= 0 || serverErrors > responses * 0.01) failures.push('server-errors');
    if (!smoke && (payments < paymentTarget * 0.9 || payments > paymentTarget * 1.1)) failures.push('payments');
    if (run.k6Exit !== 0 || run.integrityExit !== 0 || run.stoppedFor || !report.integrity.passed ||
        !prepPassed || !drainResult.passed) failures.push('integrity');
    if (waves.some(wave => !wave.passed) || unsupportedFixtures.length || uniqueRefundIds.size !== slots.length ||
        uniqueReservationIds.size !== slots.length || refundScreen?.total !== expectedQuantity ||
        refundScreen?.available !== expectedQuantity || [refundScreen?.issued, refundScreen?.sold, refundScreen?.held,
            refundScreen?.pending, refundScreen?.paying].some(value => value !== 0)) failures.push('refunds');
    return {...report, runId:run.runId, mode:run.mode, stable, waves, failures, passed:failures.length === 0,
        drain:drainResult,
        unexpectedFixtureIds:unsupportedFixtures, queueWindows:summarizeQueueWindows(run, monitoringWindows, monitoringRanges)};
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    const directory = process.argv[2];
    if (!directory) throw new Error('Usage: node Assess-Endurance.mjs <endurance run directory>');
    const readFile = name => readFileSync(join(directory, name), 'utf8').replace(/^\uFEFF/, '');
    const json = name => JSON.parse(readFile(name));
    const optionalJson = name => existsSync(join(directory, name)) ? json(name) : undefined;
    const readAudit = name => readFile(name).split(/\r?\n/).filter(line => line.startsWith('AUDIT {'))
        .map(line => JSON.parse(line.slice(6)));
    const checkpoints = readdirSync(directory).filter(name => /^live-\d+\.json$/.test(name)).map(name => {
        const {startedAt, passed, errors} = json(name);
        return {offsetSeconds:Number(name.slice(5, -5)), startedAt, passed, errors};
    }).sort((a, b) => a.offsetSeconds - b.offsetSeconds);
    const report = assessEndurance({run:json('run.json'), summary:json('summary.json'), audit:readAudit('audit.log'),
        prepAudit:existsSync(join(directory, 'prep-audit.log')) ? readAudit('prep-audit.log') : [],
        settled:json('settled.json'), prepSettled:optionalJson('prep-settled.json'),
        drain:optionalJson('drain-35s.json'), checkpoints,
        monitoringWindows:optionalJson('prometheus-endurance-windows.json'),
        monitoringRanges:optionalJson('prometheus-ranges.json')});
    console.log(JSON.stringify(report, null, 2));
}
