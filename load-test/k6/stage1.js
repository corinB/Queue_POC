import http from 'k6/http';
import exec from 'k6/execution';
import { sleep } from 'k6';
import { setTimeout } from 'k6/timers';
import { Counter, Trend } from 'k6/metrics';
import { SharedArray } from 'k6/data';
import { QUEUE_BUCKET_MS, QUEUE_CYCLE_MS, planFor, queueSlots, refundSlots, periodicRefundWaves, verifyPeriodicFixtures, refundDispatches, queueDispatchPhase, createQueueDispatcher, createAvailabilityRouter, createAdaptiveQueueSchedule } from './schedule.mjs';
import { createServerHintQueueSchedule, recoverWaitingPoll, serverPollHint, WAITING_DEADLINE_RESERVE_MS } from './schedule.mjs';

const mode = __ENV.MODE ?? 'smoke';
const runId = __ENV.RUN_ID;
const stage2 = __ENV.STAGE2 === 'true';
const stage3 = __ENV.STAGE3 === 'true';
const adaptivePolling = __ENV.ADAPTIVE_POLLING === 'true';
const serverPollHints = __ENV.SERVER_POLL_HINTS === 'true';
const measurePollBurst = __ENV.MEASURE_POLL_BURST === 'true';
const stage3Trace = stage3 && __ENV.STAGE3_TRACE === 'true';
const comparisonMetrics = stage2 || stage3;
const endurance = mode === 'endurance' || mode === 'endurance-prep';
const periodic = mode === 'periodic' || mode === 'endurance';
const periodicPrep = mode === 'periodic-prep' || mode === 'endurance-prep';
const periodicSmoke = (periodic || periodicPrep) && __ENV.PERIODIC_SMOKE === 'true';
if (!['smoke', 'pilot', 'main', 'periodic', 'periodic-prep', 'endurance', 'endurance-prep'].includes(mode)) {
    throw new Error('Invalid MODE');
}
if (endurance && !stage3) throw new Error('Endurance requires Stage3');
const stage3QueueMode = stage3 && (mode === 'pilot' || mode === 'endurance');
if (adaptivePolling && !stage3QueueMode) throw new Error('Adaptive polling requires a Stage3 pilot or endurance run');
if (adaptivePolling && serverPollHints) throw new Error('Adaptive polling and server poll hints are mutually exclusive');
if ((serverPollHints || measurePollBurst) && !stage3QueueMode) {
    throw new Error('Server poll hints and poll burst measurement require a Stage3 pilot or endurance run');
}
if (!runId || !/^[a-zA-Z0-9_-]{1,64}$/.test(runId)) throw new Error('Invalid RUN_ID');

function localUrl(value) {
    if (!/^http:\/\/127\.0\.0\.1:\d{1,5}$/.test(value)) throw new Error('Target must be an isolated loopback port');
    return value;
}

function integerEnv(name, fallback, minimum, maximum) {
    const value = Number(__ENV[name] ?? fallback);
    if (!Number.isInteger(value) || value < minimum || value > maximum) throw new Error('Invalid ' + name);
    return value;
}

const base = localUrl(__ENV.BASE_URL ?? 'http://127.0.0.1:18180');
const directAvailability = __ENV.DIRECT_AVAILABILITY === 'true';
const pg = localUrl(__ENV.PG_URL ?? 'http://127.0.0.1:18184');
const ops = localUrl(__ENV.OPS_URL ?? base);
const screenings = JSON.parse(__ENV.SCREENINGS ?? '{}');
const screeningNames = ['queueA', 'queueB', 'normalA', 'normalB', 'refund'];
if (screeningNames.some(key => typeof screenings[key] !== 'string' || !/^[A-Za-z0-9_-]+$/.test(screenings[key])) ||
    new Set(screeningNames.map(key => screenings[key])).size !== screeningNames.length) throw new Error('Invalid SCREENINGS');

const periodicQueueUsers = periodicSmoke ? 10 : endurance ? 10000 : 5000;
const low = mode === 'smoke' ? 10 : (periodic || periodicPrep)
    ? integerEnv('QUEUE_USERS', periodicQueueUsers, 10, 10000) : mode === 'pilot'
    ? integerEnv('QUEUE_USERS', 1000, 10, 10000)
    : integerEnv('LOW_USERS', 5000, 10, 9999);
const high = mode === 'main' ? integerEnv('HIGH_USERS', 10000, low + 1, 10000) : low;
const warmup = integerEnv('WARMUP_SECONDS', 30, 0, 600) * 1000;
const prepMaxMs = 1200000;
const plan = periodicPrep ? {
    windows:[{phase:'prep', startMs:0, endMs:prepMaxMs}], phase:() => 'prep',
    activeMs:0, normalMs:0, endMs:prepMaxMs,
} : planFor(mode, warmup, low, high, periodicSmoke);
const queueVus = integerEnv('QUEUE_VUS', Math.max(1, Math.ceil(high / 250)), 1, 100);
const refundVus = periodic ? 12 : mode === 'smoke' ? 1 : 10;
const refundMode = endurance ? 'endurance' : 'periodic';
const refundWaves = (periodic || periodicPrep) ? periodicRefundWaves(periodicSmoke, refundMode) : undefined;
const refundQuantity = 19;
const allPeriodicSlots = refundWaves ? refundSlots(refundMode, 0, 1, periodicSmoke) : undefined;
const fixturePath = periodic ? __ENV.PERIODIC_FIXTURES : undefined;
if (periodic && (endurance || !periodicSmoke) && !fixturePath) {
    throw new Error(endurance ? 'Endurance runs require PERIODIC_FIXTURES' : 'Full periodic runs require PERIODIC_FIXTURES');
}
const preparedFixtures = fixturePath ? new SharedArray('periodic refund fixtures', () => {
    const entries = JSON.parse(open(fixturePath).replace(/^\uFEFF/, ''));
    return verifyPeriodicFixtures(entries, allPeriodicSlots, runId, screenings.refund, refundQuantity, Date.now());
}) : undefined;
const pollIntervalMs = 500;
const paymentTerminal = ['DECLINED', 'NO_SALE', 'EXPIRED', 'CANCELLED', 'ABANDONED', 'PURCHASE_ENDED'];
const counters = {};
for (const name of [
    'queue_poll_planned', 'queue_poll_sent', 'queue_poll_dispatched', 'queue_poll_completed', 'queue_poll_missed', 'queue_poll_buyer_busy', 'queue_poll_shard_full', 'queue_join', 'queue_rejoin',
    'queue_admitted', 'queue_end_requested', 'queue_ended', 'queue_incomplete', 'workload_http_responses',
    'workload_http_5xx', 'workload_http_transport_errors', 'workload_http_timeouts', 'purchase_started', 'purchase_payment_submitted',
    'purchase_issued', 'purchase_failed', 'purchase_incomplete', 'refund_eligible', 'refund_requested',
    'refund_accepted', 'refund_approved', 'refund_tickets_cancelled', 'refund_stock_restored',
    'refund_availability_updated', 'refund_completed', 'refund_failed', 'refund_incomplete',
]) counters[name] = new Counter(name);
if (periodic) counters.refund_missed = new Counter('refund_missed');
if (endurance) counters.refund_cancellation_observed = new Counter('refund_cancellation_observed');
if (comparisonMetrics) counters.workload_http_connection_refused = new Counter('workload_http_connection_refused');
const hintFallbackReasons = ['missing', 'invalid', 'stale', 'uncertain'];
if (stage3) {
    for (const name of ['active_waiting_end', 'active_waiting_expired']) counters[name] = new Counter(name);
}
if (serverPollHints) {
    for (const name of ['server_poll_hint_applied', 'server_poll_hint_fallback', 'server_poll_replay']) {
        counters[name] = new Counter(name);
    }
}
const pollMs = new Trend('queue_poll_ms', true);
const confirmationMs = new Trend('purchase_confirm_ms', true);
const startLagMs = new Trend('purchase_start_lag_ms', true);
const thresholds = {};
for (const window of plan.windows) {
    for (const name of Object.keys(counters)) thresholds[name + '{phase:' + window.phase + '}'] = ['count>=0'];
    thresholds['queue_poll_dispatched{phase:' + window.phase + ',scheduled_phase:' + window.phase + '}'] = ['count>=0'];
    for (const name of ['queue_poll_ms', 'purchase_confirm_ms', 'purchase_start_lag_ms']) {
        thresholds[name + '{phase:' + window.phase + '}'] = ['max>=0'];
    }
    for (const name of ['purchase_started', 'purchase_payment_submitted', 'purchase_issued', 'purchase_failed', 'purchase_incomplete',
        'purchase_confirm_ms', 'purchase_start_lag_ms']) {
        thresholds[name + '{phase:' + window.phase + ',journey:normal}'] = [name.endsWith('_ms') ? 'max>=0' : 'count>=0'];
    }
}
for (const route of ['waiting', 'admission', 'readmitted', 'pending', 'ended', 'error']) {
    thresholds['queue_poll_ms{queue_path:' + route + '}'] = ['max>=0'];
    if (comparisonMetrics) {
        thresholds['queue_poll_ms{phase:stable,queue_path:' + route + '}'] = ['max>=0'];
        thresholds['queue_poll_completed{phase:stable,queue_path:' + route + '}'] = ['count>=0'];
    }
}
for (const target of directAvailability ? ['node-a', 'node-b'] : ['base']) {
    for (const name of ['workload_http_responses', 'workload_http_transport_errors', 'workload_http_timeouts']) {
        thresholds[name + '{availability_target:' + target + '}'] = ['count>=0'];
    }
}
if (comparisonMetrics) {
    for (const name of ['workload_http_responses', 'workload_http_5xx', 'workload_http_transport_errors',
        'workload_http_timeouts', 'workload_http_connection_refused']) {
        thresholds[name + '{phase:stable,route:queue_poll}'] = ['count>=0'];
    }
}
if (serverPollHints) {
    for (const reason of hintFallbackReasons) {
        thresholds['server_poll_hint_fallback{phase:stable,hint_reason:' + reason + '}'] = ['count>=0'];
    }
}

const scenarios = periodicPrep ? {
    refundPreparation: {
        executor:'shared-iterations', exec:'preparePeriodicRefund', vus:4,
        iterations:allPeriodicSlots.length, maxDuration:prepMaxMs + 'ms', gracefulStop:'0s',
    },
} : {
    queue: {
        executor: 'per-vu-iterations', exec: 'queue', vus: queueVus, iterations: 1,
        maxDuration: (plan.endMs + 4000) + 'ms', gracefulStop: '0s',
    },
    normal: {
        executor: 'constant-arrival-rate', exec: 'normal', rate: 3, timeUnit: '1s',
        duration: plan.normalMs + 'ms', preAllocatedVUs: 32, maxVUs: 120,
        gracefulStop: (plan.endMs - plan.normalMs) + 'ms',
    },
};
if (mode !== 'pilot' && !periodicPrep) scenarios.refunds = {
    executor: 'per-vu-iterations', exec: periodic ? 'periodicRefunds' : 'refunds', vus: refundVus, iterations: 1,
    maxDuration: (plan.endMs + 4000) + 'ms', gracefulStop: '0s',
};

export const options = {
    scenarios,
    thresholds,
    summaryTrendStats: ['count', 'min', 'med', 'p(95)', 'p(99)', 'max'],
    tags: { run_id: runId },
    systemTags: ['name', 'method', 'status', 'scenario', 'expected_response'],
    batch: 32,
    batchPerHost: 32,
    maxRedirects: 0,
};

function elapsed() { return Date.now() - exec.scenario.startTime; }
function phase() { return plan.phase(elapsed()); }
function waitAsync(target) {
    return new Promise(resolve => setTimeout(resolve, Math.max(0, target - elapsed())));
}
function sleepUntil(target) {
    const remaining = target - elapsed();
    if (remaining > 0) sleep(remaining / 1000);
}
function add(name, tags, value = 1) { counters[name].add(value, tags); }
function audit(record) {
    console.info('AUDIT ' + JSON.stringify({runId, recordedAt: new Date().toISOString(), ...record}));
}
function violation(record) {
    audit({type: 'invariant_violation', ...record});
    exec.test.abort('Workload observed invalid business IDs or quantities');
}
function timedTags(journey, origin) {
    return {phase: phase(), journey, origin_phase: origin};
}
function withRoute(tags, route) { return {...tags, route}; }
let selectAvailabilityRoute;
function request(method, url, name, tags, subject, body, key) {
    selectAvailabilityRoute ??= createAvailabilityRouter(base, directAvailability, exec.vu.idInTest);
    const route = selectAvailabilityRoute(url);
    const headers = { 'X-Buyer-Id': subject.buyerId };
    if (subject.token) headers['X-Queue-Token'] = subject.token;
    if (key) headers['Idempotency-Key'] = key;
    if (body != null) headers['Content-Type'] = 'application/json';
    const requestTags = {...withRoute(tags, name), name};
    if (route.target) requestTags.availability_target = route.target;
    return {method, url: route.url, body: body == null ? null : JSON.stringify(body),
        params: {headers, timeout: '1500ms', tags: requestTags}};
}
const firstRefusals = stage3Trace ? new Set() : null;
const maxRefusalSamplesPerVu = 64;
function requestDetails(req) {
    const {phase, journey, route} = req.params.tags;
    const destinationPort = Number(/^http:\/\/127\.0\.0\.1:(\d+)(?:\/|$)/.exec(req.url)?.[1]);
    return {phase, journey, route, method: req.method, destinationPort};
}
function refusalSample(req, sentAt, response) {
    if (sentAt === undefined || firstRefusals.size >= maxRefusalSamplesPerVu) return;
    const details = requestDetails(req);
    const key = details.destinationPort + '/' + details.route;
    if (firstRefusals.has(key)) return;
    firstRefusals.add(key);
    audit({type: 'client_transport_refusal', ...details, vu: exec.vu.idInTest, sentAt,
        receivedAt: new Date().toISOString(), httpClass: 'transport', httpStatus: response.status,
        k6ErrorCode: Number.isInteger(response.error_code) ? response.error_code : undefined});
}
function responseData(response, tags, req, sentAt) {
    if (response.status === 0) {
        add('workload_http_transport_errors', tags);
        if (response.error_code === 1050) add('workload_http_timeouts', tags);
        if (comparisonMetrics && (response.error_code === 1212 ||
            /connection refused|actively refused/i.test(response.error ?? ''))) {
            add('workload_http_connection_refused', tags);
            if (stage3Trace) refusalSample(req, sentAt, response);
        }
    } else {
        add('workload_http_responses', tags);
        add('workload_http_5xx', tags, response.status >= 500 ? 1 : 0);
    }
    let data = {};
    try { data = response.json() ?? {}; } catch { /* Preserve the HTTP status for diagnostics. */ }
    return {status: response.status, data, ok: response.status >= 200 && response.status < 300};
}
function send(req) {
    const sentAt = stage3Trace ? new Date().toISOString() : undefined;
    return responseData(http.request(req.method, req.url, req.body, req.params), req.params.tags, req, sentAt);
}
async function sendAsync(req) {
    const sentAt = stage3Trace ? new Date().toISOString() : undefined;
    const response = await http.asyncRequest(req.method, req.url, req.body, req.params);
    return responseData(response, req.params.tags, req, sentAt);
}
function uncertain(result) { return result.status === 0 || result.status >= 500 || result.data.code === 'CONCURRENT_UPDATE'; }
function sendWithReplay(req, deadline, retryIntervalMs = pollIntervalMs) {
    let result = send(req);
    if (uncertain(result) && elapsed() + retryIntervalMs < deadline) {
        sleep(retryIntervalMs / 1000);
        result = send(req);
    }
    return result;
}
function queueUrl(subject) { return base + '/api/v1/queue-entries/' + subject.entryId; }
function reservationUrl(subject, host = base) { return host + '/api/v1/reservations/' + subject.reservationId; }
function joinRequest(subject, tags) {
    return request('POST', base + '/api/v1/screenings/' + subject.screeningId + '/queue-entries',
        'queue_join', tags, subject, null, subject.buyerId + '-join-' + subject.generation);
}
function newPoll(subject, tags) {
    return request('POST', queueUrl(subject) + '/poll', 'queue_poll', tags, subject,
        {requestedAt: new Date().toISOString()}, subject.buyerId + '-poll-' + subject.pollIndex++);
}
function setJoined(subject, result, trackObservation = false) {
    if (!result.ok || !result.data.entry?.entryId || !result.data.queueToken) return false;
    subject.entryId = result.data.entry.entryId;
    subject.token = result.data.queueToken;
    subject.status = result.data.entry.status;
    if (adaptivePolling) subject.position = result.data.entry.position;
    subject.expiresAt = Date.parse(result.data.entry.queueExpiresAt);
    if (trackObservation) subject.observedAt = Date.parse(result.data.entry.observedAt);
    subject.reservationId = result.data.entry.reservationId;
    return true;
}
function applyEntry(subject, result, trackObservation = false) {
    if (adaptivePolling) subject.position = result.ok ? result.data.position : undefined;
    if (!result.ok || !result.data.entryId) return;
    if (result.data.entryId !== subject.entryId ||
        (subject.reservationId && result.data.reservationId && subject.reservationId !== result.data.reservationId)) {
        violation({buyerId: subject.buyerId, entryId: subject.entryId, reservationId: subject.reservationId, response: result.data});
    }
    if (trackObservation) {
        const observedAt = Date.parse(result.data.observedAt);
        if (Number.isFinite(subject.observedAt) && observedAt < subject.observedAt) return;
        subject.observedAt = observedAt;
    }
    subject.status = result.data.status;
    subject.expiresAt = Date.parse(result.data.queueExpiresAt);
    if (result.data.reservationId) subject.reservationId = result.data.reservationId;
}
function clearEntry(subject) {
    subject.generation++;
    subject.entryId = undefined;
    subject.token = undefined;
    subject.status = undefined;
    if (adaptivePolling) subject.position = undefined;
    subject.expiresAt = undefined;
    subject.observedAt = undefined;
    subject.reservationId = undefined;
    subject.closing = false;
}
function preparationPending(status) {
    return stage3 && (status === 'PREPARING' || status === 'PREPARATION_CLOSING');
}
function awaitingAdmission(status) {
    return status === 'WAITING' || preparationPending(status);
}
function admissionPollDelay(status) {
    return preparationPending(status) ? QUEUE_CYCLE_MS : pollIntervalMs;
}
function pollPath(before, result, sent) {
    if (!result.ok) return 'error';
    if (result.status === 202 || preparationPending(result.data.status)) return 'pending';
    if (result.data.status === 'ADMITTED') return before === 'ADMITTED' ? 'readmitted' : 'admission';
    if (result.data.status === 'ENDED') return 'ended';
    if (result.data.status === 'WAITING' && result.data.position === 1 &&
        Date.parse(result.data.lastRenewedAt) < Date.parse(sent)) return 'admission';
    return 'waiting';
}

function queueActions(subject, tags, pollPermitted) {
    if (!subject.entryId) return {kind: 'join', req: joinRequest(subject, tags)};
    if (subject.closing || !pollPermitted) {
        return {kind: 'observe', req: request('GET', queueUrl(subject), 'queue_end_observe', tags, subject)};
    }
    if (subject.status === 'ADMITTED' && subject.reservationId) {
        return {kind: 'abandon', req: request('POST', reservationUrl(subject) + '/abandonment',
            'queue_abandon', tags, subject, null, subject.buyerId + '-abandon-' + subject.generation)};
    }
    return {kind: 'poll', req: newPoll(subject, tags)};
}

const phaseSamples = new Set();

async function runQueueAction(subject, {kind, req}, tags, scheduledAt, pollBuckets) {
    const sentAt = Date.now();
    const sent = new Date(sentAt).toISOString();
    const dispatchedAt = sentAt - exec.scenario.startTime;
    const timing = queueDispatchPhase(plan, scheduledAt, dispatchedAt);
    Object.assign(req.params.tags, timing);
    const countPoll = at => {
        if (!pollBuckets) return;
        const bucket = Math.floor(at / QUEUE_BUCKET_MS);
        pollBuckets[bucket] = (pollBuckets[bucket] ?? 0) + 1;
    };
    if (kind === 'poll') {
        countPoll(dispatchedAt);
        add('queue_poll_sent', tags);
        add('queue_poll_dispatched', {...tags, ...timing});
    }
    if (kind === 'join') add(subject.generation > 0 ? 'queue_rejoin' : 'queue_join', tags);
    if (kind === 'abandon') add('queue_end_requested', tags);
    const response = await http.asyncRequest(req.method, req.url, req.body, req.params);
    const original = responseData(response, req.params.tags, req, sent);
    let delay = QUEUE_CYCLE_MS;
    if (kind === 'join') {
        if (setJoined(subject, original, serverPollHints) && subject.status === 'ENDED') clearEntry(subject);
        return {dispatchedAt, delay};
    }
    if (kind === 'abandon') {
        subject.closing = original.ok;
        return {dispatchedAt, delay};
    }
    const before = subject.status;
    let result = original;
    if (serverPollHints && kind === 'poll' && before === 'WAITING') {
        if (uncertain(original)) {
            add('server_poll_hint_fallback', {...tags, hint_reason:'uncertain'});
            const requestedAt = Date.parse(JSON.parse(req.body).requestedAt);
            result = await recoverWaitingPoll(original, req, requestedAt, subject.expiresAt,
                exec.scenario.startTime + plan.activeMs, {
                    now: Date.now,
                    waitUntil: target => waitAsync(target - exec.scenario.startTime),
                    replay: exact => {
                        const replayAt = elapsed();
                        const replayPhase = plan.phase(replayAt);
                        countPoll(replayAt);
                        add('server_poll_replay', {...tags, phase:replayPhase});
                        return sendAsync({...exact, params:{...exact.params, tags:{...exact.params.tags, phase:replayPhase}}});
                    },
                    observe: () => sendAsync(request('GET', queueUrl(subject), 'queue_end_observe',
                        {...tags, phase:phase()}, subject)),
                });
        } else if (original.ok && original.data.status === 'WAITING') {
            const hint = serverPollHint(subject, original.data, sentAt, Date.now());
            delay = hint.delay;
            if (hint.reason === 'applied') add('server_poll_hint_applied', tags);
            else add('server_poll_hint_fallback', {...tags, hint_reason:hint.reason});
        }
    }
    applyEntry(subject, result, serverPollHints);
    if (kind === 'poll' && original.status !== 0) {
        const routeTags = {...tags, ...timing, queue_path:pollPath(before, original, sent)};
        add('queue_poll_completed', routeTags);
        pollMs.add(response.timings.duration, routeTags);
        const sampleKey = routeTags.phase + '/' + routeTags.queue_path;
        if (!phaseSamples.has(sampleKey)) {
            phaseSamples.add(sampleKey);
            audit({type:'queue_poll_sample', ...queueIds(subject), ...routeTags, sentAt:sent,
                httpStatus:original.status, position:original.data.position, serverObservedAt:original.data.observedAt,
                latencyMs:response.timings.duration, serverInstance:response.headers['X-Load-Upstream'],
                availabilityTarget:req.params.tags.availability_target,
                code:original.data.code});
        }
    }
    if (subject.status === 'ADMITTED' && before !== 'ADMITTED') {
        add('queue_admitted', tags);
        if (subject.generation === 0) audit({type:'queue_admitted', phase:timing.phase, ...queueIds(subject)});
    }
    if (subject.status === 'ENDED') {
        add('queue_ended', tags);
        if (stage3 && before === 'WAITING' && timing.phase !== 'drain') {
            const activeTags = {...tags, phase:timing.phase};
            add('active_waiting_end', activeTags);
            if (result.data.reason === 'EXPIRED') add('active_waiting_expired', activeTags);
        }
        clearEntry(subject);
    } else if (kind === 'observe' && subject.status === 'ADMITTED' && result.ok) {
        subject.closing = false;
    }
    return {dispatchedAt, delay};
}

async function runActiveQueueSlot(subject, tags, scheduledAt, pollBuckets) {
    const withinWaitingDeadline = !serverPollHints || subject.status !== 'WAITING' ||
        Date.now() + WAITING_DEADLINE_RESERVE_MS <= subject.expiresAt;
    const action = queueActions(subject, tags, withinWaitingDeadline);
    if (action.kind !== 'poll') add('queue_poll_missed', tags);
    let schedule = await runQueueAction(subject, action, tags, scheduledAt, pollBuckets);
    if (subject.status !== 'ADMITTED') return schedule;

    // Keep the sequence for one buyer serial while other buyers continue to send on schedule.
    for (let step = 0; step < 3 && elapsed() < plan.activeMs; step++) {
        const next = queueActions(subject, tags, true);
        if (next.kind === 'poll') break;
        const sent = await runQueueAction(subject, next, tags, scheduledAt, pollBuckets);
        if (next.kind === 'join') schedule = sent;
        if (subject.entryId && subject.status !== 'ADMITTED') break;
    }
    return schedule;
}
function queueIds(subject) {
    return {buyerId: subject.buyerId, screeningId: subject.screeningId, entryId: subject.entryId,
        reservationId: subject.reservationId, queueStatus: subject.status};
}

export async function queue() {
    const clockOwner = exec.scenario.iterationInTest === 0;
    if ((comparisonMetrics || periodic) && clockOwner) {
        audit({type:'stage2_clock', queueStartMs:exec.scenario.startTime});
    }
    const slots = queueSlots(high, exec.scenario.iterationInTest, queueVus).map(slot => ({
        ...slot, buyerId: runId + '-q-' + slot.id, screeningId: screenings[slot.screening], generation: 0, pollIndex: 0,
    }));
    const adaptiveSchedule = adaptivePolling ? createAdaptiveQueueSchedule(slots) : null;
    const serverSchedule = serverPollHints ? createServerHintQueueSchedule(slots) : null;
    const dynamicSchedule = adaptiveSchedule ?? serverSchedule;
    const pollBuckets = measurePollBurst ? Array(Math.ceil(plan.activeMs / QUEUE_BUCKET_MS)).fill(0) : null;
    const buckets = Array.from({length: QUEUE_CYCLE_MS / QUEUE_BUCKET_MS}, () => []);
    if (!dynamicSchedule) {
        for (const slot of slots) buckets[slot.offset / QUEUE_BUCKET_MS].push(slot);
    }
    const dispatcher = createQueueDispatcher(32);
    for (let scheduled = 0; scheduled < plan.activeMs; scheduled += QUEUE_BUCKET_MS) {
        await waitAsync(scheduled);
        const tags = {phase: plan.phase(scheduled), journey: 'queue'};
        if (periodic && clockOwner && scheduled === plan.windows[1].startMs) {
            audit({type:'phase_start', phase:'stable', scheduledAtMs:scheduled,
                queueStartMs:exec.scenario.startTime});
        }
        const due = dynamicSchedule ? dynamicSchedule.take(scheduled)
            : buckets[(scheduled % QUEUE_CYCLE_MS) / QUEUE_BUCKET_MS];
        for (const subject of due) {
            if (subject.id >= plan.population(scheduled)) continue;
            add('queue_poll_planned', tags);
            if (elapsed() >= Math.min(scheduled + 500, plan.activeMs)) {
                add('queue_poll_missed', tags);
                adaptiveSchedule?.reschedule(subject, scheduled, elapsed(), false);
                serverSchedule?.reschedule(subject, scheduled, elapsed());
                continue;
            }
            const dispatch = dispatcher.submit(subject.id, async () => {
                const {dispatchedAt, delay} = await runActiveQueueSlot(subject, tags, scheduled, pollBuckets);
                adaptiveSchedule?.reschedule(subject, scheduled, elapsed());
                const waitingExpiry = subject.status === 'WAITING' ? subject.expiresAt - exec.scenario.startTime : undefined;
                serverSchedule?.reschedule(subject, dispatchedAt, elapsed(), delay, waitingExpiry);
            });
            if (dispatch !== 'sent') {
                add('queue_poll_missed', tags);
                add(dispatch === 'busy' ? 'queue_poll_buyer_busy' : 'queue_poll_shard_full', tags);
                adaptiveSchedule?.reschedule(subject, scheduled, elapsed(), false);
                serverSchedule?.reschedule(subject, scheduled, elapsed());
            }
        }
    }
    await waitAsync(plan.activeMs);
    await dispatcher.idle();
    if (pollBuckets) {
        audit({type:'queue_poll_buckets', vu: exec.vu.idInTest, queueStartMs:exec.scenario.startTime,
            bucketMs: QUEUE_BUCKET_MS, counts:pollBuckets});
    }

    // Inspect waiting entries only after their measured TTL. Abandon admitted entries immediately.
    const drainTags = {phase:'drain', journey:'queue'};
    while (elapsed() + 1500 < plan.endMs) {
        const outstanding = slots.filter(subject => subject.entryId);
        if (!outstanding.length) break;
        const now = Date.now();
        for (const subject of outstanding) {
            if (now < (subject.drainCheckAt ?? 0) ||
                (subject.status !== 'ADMITTED' && Number.isFinite(subject.expiresAt) && now < subject.expiresAt)) continue;
            const action = queueActions(subject, drainTags, subject.status === 'ADMITTED');
            if (action.kind === 'poll') continue;
            if (dispatcher.submit(subject.id, () => runQueueAction(subject, action, drainTags, plan.activeMs)) === 'sent') {
                subject.drainCheckAt = now + 2000;
            }
        }
        await waitAsync(elapsed() + pollIntervalMs);
    }
    await dispatcher.idle();
    for (const subject of slots.filter(item => item.entryId)) {
        add('queue_incomplete', drainTags);
        audit({type:'queue_incomplete', phase:'drain', ...queueIds(subject)});
    }
    await waitAsync(plan.endMs);
}
function purchaseIds(subject) {
    return {...queueIds(subject), quantity: subject.quantity, orderId: subject.orderId,
        holdId: subject.holdId, pgPaymentKey: subject.pgPaymentKey, attemptId: subject.attemptId,
        issuedQuantity: subject.issuedQuantity, validQuantity: subject.validQuantity,
        firstPaymentAt: subject.firstPaymentAt, paymentSubmissionPhase: subject.paymentSubmissionPhase,
        issuedAt: subject.issuedAt};
}
function purchaseCall(subject, method, path, label, body, deadline) {
    const tags = timedTags(subject.journey, subject.origin);
    const key = method === 'GET' ? undefined : subject.buyerId + '-' + label;
    const req = request(method, reservationUrl(subject) + path, label, tags, subject, body, key);
    return key ? sendWithReplay(req, deadline) : send(req);
}
function purchaseError(subject, step, result, outcome = 'failed') {
    subject.lastStep = step;
    subject.lastStatus = result?.data.status;
    subject.lastHttpStatus = result?.status;
    subject.lastError = result?.data.code;
    return outcome;
}
function tryPurchase(subject, intakeDeadline, settlingDeadline) {
    const joined = sendWithReplay(joinRequest(subject, timedTags(subject.journey, subject.origin)), intakeDeadline);
    if (!setJoined(subject, joined)) return purchaseError(subject, 'queue_join', joined, uncertain(joined) ? 'incomplete' : 'failed');
    while (awaitingAdmission(subject.status) && elapsed() < intakeDeadline) {
        const request = newPoll(subject, timedTags(subject.journey, subject.origin));
        const result = stage3 ? sendWithReplay(request, intakeDeadline, admissionPollDelay(subject.status)) : send(request);
        applyEntry(subject, result);
        if (!result.ok && !uncertain(result)) return purchaseError(subject, 'queue_poll', result);
        if (awaitingAdmission(subject.status)) {
            if (stage3) sleepUntil(Math.min(elapsed() + admissionPollDelay(subject.status), intakeDeadline));
            else sleep(pollIntervalMs / 1000);
        }
    }
    if (subject.status !== 'ADMITTED' || !subject.reservationId) {
        return purchaseError(subject, 'queue_admission', undefined, subject.status === 'ENDED' ? 'failed' : 'incomplete');
    }
    if (elapsed() >= intakeDeadline) return purchaseError(subject, 'intake_cutoff', undefined, 'incomplete');
    const selected = purchaseCall(subject, 'PUT', '/selection', 'purchase_select', {
        quantity: subject.quantity, expectedSelectionVersion: 0,
    }, intakeDeadline);
    if (!selected.ok) return purchaseError(subject, 'selection', selected);
    if (elapsed() >= intakeDeadline) return purchaseError(subject, 'intake_cutoff', undefined, 'incomplete');
    const held = purchaseCall(subject, 'POST', '/holds', 'purchase_hold', {
        selectionVersion: selected.data.selectionVersion,
    }, intakeDeadline);
    if (!held.ok) return purchaseError(subject, 'hold', held);
    subject.orderId = held.data.orderId;
    subject.holdId = held.data.holdId;
    if (elapsed() >= intakeDeadline) return purchaseError(subject, 'intake_cutoff', undefined, 'incomplete');
    const authTags = timedTags(subject.journey, subject.origin);
    const authenticated = sendWithReplay(request('POST', pg + '/mock/v1/authentications', 'purchase_authenticate',
        authTags, subject, {orderId: subject.orderId, amountInWon: held.data.amountInWon},
        subject.buyerId + '-auth'), intakeDeadline);
    if (!authenticated.ok || !authenticated.data.pgPaymentKey) return purchaseError(subject, 'authentication', authenticated);
    subject.pgPaymentKey = authenticated.data.pgPaymentKey;
    if (elapsed() >= intakeDeadline) return purchaseError(subject, 'intake_cutoff', undefined, 'incomplete');

    const sent = Date.now();
    subject.firstPaymentAt = new Date(sent).toISOString();
    subject.paymentSubmissionPhase = phase();
    add('purchase_payment_submitted', timedTags(subject.journey, subject.origin));
    let payment = purchaseCall(subject, 'POST', '/payment-attempts', 'purchase_payment',
        {pgPaymentKey: subject.pgPaymentKey}, intakeDeadline);
    subject.attemptId = payment.data.attemptId;
    if (!payment.ok && !uncertain(payment)) return purchaseError(subject, 'payment', payment);
    while (true) {
        const state = payment.data.status;
        if (state === 'ISSUED') {
            const issueTime = Date.now();
            const confirmed = purchaseCall(subject, 'GET', '', 'purchase_verify_issuance');
            if (confirmed.ok && confirmed.data.status === 'ISSUED') {
                if (confirmed.data.reservationId !== subject.reservationId || confirmed.data.orderId !== subject.orderId ||
                    confirmed.data.validQuantity !== subject.quantity || confirmed.data.issuedQuantity !== subject.quantity) {
                    violation({phase: phase(), ...purchaseIds(subject), response: confirmed.data});
                }
                subject.issuedQuantity = confirmed.data.issuedQuantity;
                subject.validQuantity = confirmed.data.validQuantity;
                subject.cancellationDeadline = confirmed.data.cancellationDeadline;
                subject.issuedAt = new Date(issueTime).toISOString();
                confirmationMs.add(issueTime - sent, timedTags(subject.journey, subject.origin));
                return 'issued';
            }
        }
        if (paymentTerminal.includes(state) || state === 'NOT_SENT') return purchaseError(subject, 'payment', payment);
        if (elapsed() + pollIntervalMs + 1500 >= settlingDeadline) {
            return purchaseError(subject, 'issuance', payment, 'incomplete');
        }
        sleep(pollIntervalMs / 1000);
        const path = subject.attemptId ? '/payment-attempts/' + subject.attemptId : '';
        payment = purchaseCall(subject, 'GET', path, 'purchase_observe_payment');
        if (payment.data.attemptId) subject.attemptId = payment.data.attemptId;
    }
}
function purchase(screening, quantity, journey, id, scheduledAt, intakeDeadline, settlingDeadline) {
    const subject = {
        buyerId: runId + '-' + journey + '-' + id, quantity, screeningId: screenings[screening],
        generation: 0, pollIndex: 0, journey, origin: phase(), startedAt: new Date().toISOString(),
    };
    const startTags = timedTags(journey, subject.origin);
    add('purchase_started', startTags);
    startLagMs.add(Math.max(0, elapsed() - scheduledAt), startTags);
    const outcome = tryPurchase(subject, intakeDeadline, settlingDeadline);
    if (outcome !== 'issued' && !subject.firstPaymentAt && elapsed() + 1500 < settlingDeadline) {
        const tags = timedTags(journey, subject.origin);
        const req = subject.reservationId
            ? request('POST', reservationUrl(subject) + '/abandonment', 'purchase_abandon', tags,
                subject, null, subject.buyerId + '-abandon')
            : subject.entryId ? request('DELETE', queueUrl(subject), 'purchase_withdraw', tags, subject) : null;
        if (req) {
            const sentAt = stage3Trace ? new Date().toISOString() : undefined;
            const result = send(req);
            if (stage3Trace) {
                const resultCode = typeof result.data.code === 'string' && /^[A-Z][A-Z0-9_]{0,63}$/.test(result.data.code)
                    ? result.data.code : undefined;
                audit({type: 'purchase_cleanup', ...requestDetails(req), ...queueIds(subject),
                    requestId: subject.buyerId + '-cleanup-' + subject.generation, sentAt,
                    receivedAt: new Date().toISOString(), httpStatus: result.status, resultCode,
                    purchaseOutcome: outcome, failureStep: subject.lastStep});
            }
        }
    }
    add('purchase_' + outcome, timedTags(journey, subject.origin));
    audit({type:'purchase', journey, phase:phase(), originPhase:subject.origin, outcome, startedAt:subject.startedAt,
        scheduledAtMs: scheduledAt, lastStep:subject.lastStep, lastStatus:subject.lastStatus,
        lastError:subject.lastError, lastHttpStatus:subject.lastHttpStatus, ...purchaseIds(subject)});
    return {subject, outcome};
}
export function normal() {
    const index = exec.scenario.iterationInTest;
    const scheduledAt = Math.round(index * 1000 / 3);
    if (elapsed() >= plan.activeMs) return;
    purchase(index % 2 ? 'normalB' : 'normalA', 2, 'normal', index, scheduledAt, plan.activeMs, plan.endMs);
}

function refundRequest(subject, method, path, label, target = base) {
    const tags = timedTags('refund', 'refund');
    const reservation = reservationUrl(subject, target);
    const url = target === ops && label === 'refund_observe_ops'
        ? target + '/ops/v1/reservations/' + subject.reservationId : reservation + path;
    return request(method, url, label, tags, subject, null,
        method === 'POST' ? subject.buyerId + '-refund' : undefined);
}
function refundTiming(slot) {
    return {fixtureId:slot.id, wave:slot.wave, kind:slot.kind, waveSize:slot.waveSize,
        scheduledAtMs:slot.refundAt,
        scheduledAt:new Date(exec.scenario.startTime + slot.refundAt).toISOString()};
}
function finishRefund(record, outcome) {
    const {subject, refundId, events, status, lastHttpStatus, lastError, scheduledAt, slot} = record;
    add('refund_' + outcome, timedTags('refund', 'refund'));
    audit({type:'refund', phase:phase(), outcome, refundId, events, status, lastHttpStatus,
        lastError, scheduledAtMs:scheduledAt, ...purchaseIds(subject),
        ...(slot ? {...refundTiming(slot), actualSendAt:events.requested} : {})});
}
function refundEvent(record, event) {
    if (record.events[event]) return;
    record.events[event] = new Date().toISOString();
    add('refund_' + event, timedTags('refund', 'refund'));
}
async function beginRefund(subject, scheduledAt, slot) {
    const record = {subject, scheduledAt, slot, events:{}};
    const tags = timedTags('refund', 'refund');
    const req = request('POST', reservationUrl(subject) + '/cancellation-requests', 'refund_submit',
        tags, subject, null, subject.buyerId + '-refund');
    refundEvent(record, 'requested');
    const response = sendAsync(req);
    if (slot) audit({type:'refund_sent', phase:tags.phase, ...refundTiming(slot),
        actualSendAt:record.events.requested, ...purchaseIds(subject)});
    applyRefundResponse(record, await response);
    return record;
}
function applyRefundResponse(record, result) {
    record.status = result.data.status ?? record.status;
    record.lastHttpStatus = result.status;
    record.lastError = result.data.code;
    if (result.ok && result.data.refundId) {
        if (record.refundId && record.refundId !== result.data.refundId) {
            violation({phase:phase(), ...purchaseIds(record.subject), refundId:record.refundId, otherRefundId:result.data.refundId});
        }
        record.refundId = result.data.refundId;
        refundEvent(record, 'accepted');
    }
    if (record.status === 'CANCELLED') refundEvent(record, 'approved');
}
async function observeRefund(record, sendRequest) {
    const {subject} = record;
    if (!record.refundId) {
        const reservation = await sendRequest(refundRequest(subject, 'GET', '', 'refund_discover'));
        if (reservation.ok && reservation.data.cancellationRequest) {
            applyRefundResponse(record, {...reservation, data:reservation.data.cancellationRequest});
        }
        return;
    }
    if (record.status !== 'CANCELLED') {
        const result = await sendRequest(refundRequest(subject, 'GET', '/cancellation-requests/' + record.refundId, 'refund_observe'));
        applyRefundResponse(record, result);
        if (record.status === 'REFUND_DECLINED') {
            finishRefund(record, 'failed');
            record.done = true;
        }
        if (record.status !== 'CANCELLED') return;
    }
    if (endurance) {
        const reservation = await sendRequest(refundRequest(subject, 'GET', '', 'refund_verify_quantity'));
        if (!reservation.ok) return;
        if (reservation.data.validQuantity !== 0) {
            violation({phase:phase(), ...purchaseIds(subject), refundId:record.refundId, response:reservation.data});
        }
        // Store settlement verifies stock and Redis separately. This Pod cannot use the loopback operations API.
        refundEvent(record, 'tickets_cancelled');
        finishRefund(record, 'cancellation_observed');
        record.done = true;
        return;
    }
    const result = await sendRequest(refundRequest(subject, 'GET', '', 'refund_observe_ops', ops));
    const completed = name => result.data.steps?.some(step => step.name === name && step.status === 'COMPLETED');
    if (completed('CANCELLATION')) refundEvent(record, 'tickets_cancelled');
    if (completed('STOCK_RESTORE')) refundEvent(record, 'stock_restored');
    if (completed('AVAILABILITY_UPDATE')) refundEvent(record, 'availability_updated');
    if (record.events.tickets_cancelled && record.events.stock_restored && record.events.availability_updated) {
        const reservation = await sendRequest(refundRequest(subject, 'GET', '', 'refund_verify_quantity'));
        if (!reservation.ok) return;
        if (reservation.data.validQuantity !== 0) {
            violation({phase:phase(), ...purchaseIds(subject), refundId:record.refundId, response:reservation.data});
        }
        finishRefund(record, 'completed');
        record.done = true;
    }
}

function acceptRefundRecord(record, pending) {
    if (!record.refundId && record.lastHttpStatus > 0 && record.lastHttpStatus < 500 && record.lastError !== 'CONCURRENT_UPDATE') {
        finishRefund(record, 'failed');
    } else pending.push(record);
}

export async function refunds() {
    const slots = refundSlots(mode, exec.scenario.iterationInTest, refundVus);
    const ready = [];
    slots.forEach((slot, index) => {
        sleepUntil(slot.purchaseAt);
        const cutoff = Math.min(mode === 'smoke' ? 20000 : 600000, slots[index + 1]?.purchaseAt ?? Infinity);
        if (elapsed() >= cutoff) return;
        const result = purchase('refund', refundQuantity, 'refund_prep', slot.id, slot.purchaseAt, cutoff, cutoff);
        if (result.outcome === 'issued' && Date.parse(result.subject.cancellationDeadline) > exec.scenario.startTime + slot.refundAt) {
            ready.push({...slot, subject:result.subject});
            add('refund_eligible', timedTags('refund', 'refund'));
        }
    });
    const refundEnd = mode === 'smoke' ? 35000 : 1810000;
    const responses = await refundDispatches(ready, refundEnd, elapsed,
        waitAsync,
        slot => beginRefund(slot.subject, slot.refundAt),
        slot => finishRefund({subject:slot.subject, events:{}, scheduledAt:slot.refundAt}, 'incomplete'));
    const pending = [];
    for (const record of responses) acceptRefundRecord(record, pending);
    while (pending.some(record => !record.done) && elapsed() + 6000 < plan.endMs) {
        for (const record of pending) {
            if (!record.done && elapsed() + 6000 < plan.endMs) await observeRefund(record, send);
        }
        if (pending.some(record => !record.done)) sleep(pollIntervalMs / 1000);
    }
    for (const record of pending.filter(record => !record.done)) finishRefund(record, 'incomplete');
}

function missPeriodicRefund(slot, reason, subject) {
    const tags = {phase:plan.phase(slot.refundAt), journey:'refund'};
    add('refund_missed', tags);
    audit({type:'refund_missed', phase:tags.phase, reason, ...refundTiming(slot),
        ...(subject ? purchaseIds(subject) : {quantity:refundQuantity})});
}

export function preparePeriodicRefund() {
    const slot = allPeriodicSlots[exec.scenario.iterationInTest];
    const now = elapsed();
    const {subject, outcome} = purchase('refund', refundQuantity, 'refund_prep', slot.id, now, now + 65000, now + 90000);
    audit({type:'refund_fixture', phase:'prep', fixtureId:slot.id, outcome, ...purchaseIds(subject),
        cancellationDeadline:subject.cancellationDeadline});
}

export async function periodicRefunds() {
    const slots = refundSlots(mode, exec.scenario.iterationInTest, refundVus, periodicSmoke);
    const ready = [];
    for (const [index, slot] of slots.entries()) {
        if (preparedFixtures) {
            ready.push({...slot, subject:preparedFixtures[slot.id]});
            add('refund_eligible', timedTags('refund', 'refund'));
            continue;
        }
        sleepUntil(slot.purchaseAt);
        const cutoff = Math.min(plan.windows[1].startMs, slots[index + 1]?.purchaseAt ?? Infinity);
        if (elapsed() >= cutoff) {
            missPeriodicRefund(slot, 'fixture_prep_slot_missed');
            continue;
        }
        const {subject, outcome} = purchase('refund', refundQuantity, 'refund_prep', slot.id, slot.purchaseAt, cutoff, cutoff);
        if (outcome !== 'issued') {
            missPeriodicRefund(slot, 'fixture_' + outcome, subject);
        } else if (!(Date.parse(subject.cancellationDeadline) > exec.scenario.startTime + slot.refundAt)) {
            missPeriodicRefund(slot, 'fixture_deadline', subject);
        } else {
            ready.push({...slot, subject});
            add('refund_eligible', timedTags('refund', 'refund'));
        }
    }

    const pending = [];
    const dispatched = refundDispatches(ready, plan.activeMs, elapsed, waitAsync, async slot => {
        if (Date.now() >= Date.parse(slot.subject.cancellationDeadline)) {
            missPeriodicRefund(slot, 'dispatch_deadline', slot.subject);
        } else if (elapsed() >= slot.refundAt + QUEUE_CYCLE_MS) {
            missPeriodicRefund(slot, 'dispatch_slot_missed', slot.subject);
        } else {
            acceptRefundRecord(await beginRefund(slot.subject, slot.refundAt, slot), pending);
        }
    }, slot => missPeriodicRefund(slot, 'dispatch_closed', slot.subject));
    while (elapsed() + 6000 < plan.endMs) {
        await Promise.all(pending.map(record => observeRefund(record, sendAsync)));
        for (let i = pending.length - 1; i >= 0; i--) {
            if (pending[i].done) pending.splice(i, 1);
        }
        await waitAsync(elapsed() + pollIntervalMs);
    }
    await dispatched;
    for (const record of pending) finishRefund(record, 'incomplete');
    await waitAsync(plan.endMs);
}

function plannedCounts(metrics) {
    const perPhase = {};
    for (const {phase: name, startMs, endMs} of plan.windows) {
        perPhase[name] = {queuePolls:0, normalPurchases:0};
        if (adaptivePolling || serverPollHints) {
            perPhase[name].queuePolls = metrics ? metrics['queue_poll_planned{phase:' + name + '}']?.values.count ?? 0 : null;
        } else {
            for (let at = startMs; at < Math.min(endMs, plan.activeMs); at += QUEUE_BUCKET_MS) {
                const population = plan.population(at);
                const offset = (at % QUEUE_CYCLE_MS) / QUEUE_BUCKET_MS;
                perPhase[name].queuePolls += Math.max(0, Math.floor((population - 1 - offset) / 50) + 1);
            }
        }
        const normalUntil = Math.min(endMs, plan.normalMs);
        perPhase[name].normalPurchases = Math.max(0, (normalUntil - startMs) * 3 / 1000);
    }
    return perPhase;
}

export function setup() {
    if (preparedFixtures) {
        verifyPeriodicFixtures(Array.from(preparedFixtures), allPeriodicSlots, runId,
            screenings.refund, refundQuantity, Date.now());
    }
    audit({type:'run_start', mode, directAvailability, screenings, warmupMs:mode === 'pilot' ? warmup : undefined, low, high, queueVus,
        durationMs:plan.endMs, windows:plan.windows, planned:plannedCounts(), refundWaves,
        ...(adaptivePolling ? {adaptivePolling} : {}),
        ...(serverPollHints ? {serverPollHints} : {}),
        ...(measurePollBurst ? {measurePollBurst} : {}),
        ...(refundWaves ? {periodicSmoke, refundQuantity, preIssuedFixtures:preparedFixtures?.length} : {})});
}

export function handleSummary(data) {
    const summary = {
        schemaVersion:1, runId, mode, directAvailability, durationMs:plan.endMs, actualDurationMs:data.state.testRunDurationMs,
        windows:plan.windows, planned:plannedCounts(data.metrics), screenings, low, high, queueVus,
        ...(adaptivePolling ? {adaptivePolling} : {}),
        ...(serverPollHints ? {serverPollHints} : {}),
        ...(measurePollBurst ? {measurePollBurst} : {}),
        refundTarget:refundWaves ? allPeriodicSlots.length
            : mode === 'main' ? 100 : mode === 'smoke' ? 1 : 0,
        refundWaves, ...(refundWaves ? {periodicSmoke, refundQuantity, preIssuedFixtures:preparedFixtures?.length} : {}),
        metrics:Object.fromEntries(Object.entries(data.metrics).map(([name, metric]) => [name, metric.values])),
    };
    return {
        [__ENV.SUMMARY_PATH ?? 'stage1-summary.json']:JSON.stringify(summary, null, 2),
        stdout:JSON.stringify({runId, mode, planned:summary.planned, actualDurationMs:summary.actualDurationMs}) + '\n',
    };
}
