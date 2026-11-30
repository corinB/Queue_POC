import assert from 'node:assert/strict';
import { registerHooks } from 'node:module';
import test from 'node:test';

let nextFixture = 0;

// Exercise the real k6 entry point without processes, sockets, or wall-clock sleeps.
function harness(stage3, handle, trace = false, environment = {}) {
    const start = Date.parse('2026-12-10T09:00:00Z');
    const state = {now: start, calls: [], sleeps: [], samples: [], audits: []};
    const originalDate = globalThis.Date;
    const originalInfo = console.info;
    const originalEnv = globalThis.__ENV;
    const mock = {
        exec: {
            scenario: {iterationInTest: 0, startTime: start},
            vu: {idInTest: 1},
            test: {abort(message) { throw new Error(message); }},
        },
        http: {
            request(method, url, body, params) {
                const call = {method, url, body, headers: params.headers, at: state.now - start};
                state.calls.push(call);
                const response = handle(call);
                state.now += response.elapsedMs ?? 0;
                return {status: response.status ?? 200, error_code: response.errorCode,
                    timings: {duration: 1}, headers: {'X-Load-Upstream': 'booking'},
                    json: () => response.data ?? {}};
            },
            async asyncRequest(...args) { return this.request(...args); },
        },
        sleep(seconds) {
            state.sleeps.push(seconds);
            state.now += seconds * 1000;
        },
        setTimeout(resolve, millis) {
            state.now += millis;
            resolve();
        },
        Metric: class {
            constructor(name) { this.name = name; }
            add(value, tags) { state.samples.push({name: this.name, value, tags}); }
        },
    };
    const sources = new Map([
        ['k6/http', 'export default mock.http;'],
        ['k6/execution', 'export default mock.exec;'],
        ['k6', 'export const sleep = mock.sleep;'],
        ['k6/timers', 'export const setTimeout = mock.setTimeout;'],
        ['k6/metrics', 'export const Counter = mock.Metric; export const Trend = mock.Metric;'],
        ['k6/data', 'export class SharedArray { constructor(name, load) { return load(); } }'],
    ]);
    const instance = (stage3 ? 'split' : 'legacy') + '-' + nextFixture++;
    const prefix = 'mock-k6-' + instance + ':';
    const hooks = registerHooks({
        resolve(specifier, context, nextResolve) {
            return sources.has(specifier) ? {url: prefix + specifier, shortCircuit: true}
                : nextResolve(specifier, context);
        },
        load(url, context, nextLoad) {
            if (url.endsWith('/stage1.js?' + instance)) {
                return nextLoad(url, {...context, format: 'module'});
            }
            return url.startsWith(prefix) ? {format: 'module', shortCircuit: true,
                source: 'const mock = globalThis.__k6Fixture; ' + sources.get(url.slice(prefix.length))}
                : nextLoad(url, context);
        },
    });
    globalThis.__k6Fixture = mock;
    globalThis.__ENV = {MODE: 'pilot', RUN_ID: 'k6-fixture', STAGE3: String(stage3), STAGE3_TRACE: String(trace),
        QUEUE_USERS: '10', SCREENINGS: JSON.stringify({
            queueA: 'queue-a', queueB: 'queue-b', normalA: 'normal-a', normalB: 'normal-b', refund: 'refund',
        }), ...environment};
    globalThis.Date = class extends originalDate {
        constructor(...args) { super(...(args.length ? args : [state.now])); }
        static now() { return state.now; }
    };
    console.info = line => {
        if (line.startsWith('AUDIT ')) state.audits.push(JSON.parse(line.slice(6)));
    };
    return {state, exec: mock.exec, load: () => import('./stage1.js?' + instance), close() {
        hooks.deregister();
        globalThis.Date = originalDate;
        globalThis.__ENV = originalEnv;
        console.info = originalInfo;
        delete globalThis.__k6Fixture;
    }};
}

test('adaptive queue uses the observed rank, resumes after a failed poll, and keeps the same entry', async () => {
    let firstBuyerPolls = 0;
    const originalRandom = Math.random;
    Math.random = () => 0;
    const fixture = harness(true, ({headers, method, url}) => {
        const entryId = headers['X-Buyer-Id'];
        const firstBuyer = entryId === 'k6-fixture-q-0';
        if (method === 'POST' && url.endsWith('/queue-entries')) {
            return {data: {entry: {entryId, status: 'WAITING', position: firstBuyer ? 101 : 1}, queueToken: 'token'}};
        }
        if (method === 'GET') return {data: {entryId, status: 'ENDED'}};
        if (firstBuyer && ++firstBuyerPolls === 2) return {status: 0, errorCode: 1050};
        return {data: {entryId, status: 'WAITING', position: firstBuyer && firstBuyerPolls > 2 ? 101 : 1}};
    }, false, {ADAPTIVE_POLLING: 'true'});
    try {
        const scenario = await fixture.load();
        await scenario.queue();
        const {calls, samples} = fixture.state;
        const polls = buyer => calls.filter(call => call.headers['X-Buyer-Id'] === 'k6-fixture-q-' + buyer && call.url.endsWith('/poll'));
        assert.deepEqual(polls(0).slice(0, 4).map(call => call.at), [8000, 13000, 18000, 26000]);
        assert.deepEqual(polls(1).slice(0, 3).map(call => call.at), [5100, 10100, 15100]);
        assert.ok(polls(0).every(call => call.headers['X-Queue-Token'] === 'token'));
        assert.equal(calls.filter(call => call.headers['X-Buyer-Id'] === 'k6-fixture-q-0' && call.url.endsWith('/queue-entries')).length, 1);
        const planned = samples.filter(sample => sample.name === 'queue_poll_planned' && sample.tags.phase === 'stable').length;
        const report = scenario.handleSummary({state: {testRunDurationMs: 185000}, metrics: {
            'queue_poll_planned{phase:stable}': {values: {count: planned}},
        }});
        const summary = JSON.parse(report['stage1-summary.json']);
        assert.equal(summary.adaptivePolling, true);
        assert.equal(summary.planned.stable.queuePolls, planned);
        assert.ok(planned < 240);
    } finally {
        fixture.close();
        Math.random = originalRandom;
    }
});

test('endurance preparation purchases the full set before the measured scenarios start', async () => {
    const fixture = harness(true, () => assert.fail('initialization must not send requests'), false,
        {MODE:'endurance-prep', QUEUE_USERS:'10000'});
    try {
        const scenario = await fixture.load();
        assert.deepEqual(Object.keys(scenario.options.scenarios), ['refundPreparation']);
        assert.equal(scenario.options.scenarios.refundPreparation.iterations, 454);
        scenario.setup();
        assert.deepEqual(fixture.state.audits[0].windows, [{phase:'prep', startMs:0, endMs:1200000}]);
        const summary = JSON.parse(scenario.handleSummary({state:{testRunDurationMs:0}, metrics:{}})['stage1-summary.json']);
        assert.equal(summary.refundTarget * summary.refundQuantity, 8626);
    } finally {
        fixture.close();
    }
});

test('endurance smoke consumes the same pre-issued fixture contract as the full hour', async () => {
    const baseEnv = {MODE:'endurance', PERIODIC_SMOKE:'true', ADAPTIVE_POLLING:'true'};
    const missing = harness(true, () => assert.fail('initialization must not send requests'), false, baseEnv);
    try {
        await assert.rejects(missing.load(), /PERIODIC_FIXTURES/);
    } finally {
        missing.close();
    }

    const originalOpen = globalThis.open;
    globalThis.open = path => {
        assert.equal(path, '/work/refund-fixtures.json');
        return JSON.stringify(Array.from({length:24}, (_, fixtureId) => ({
            fixtureId, outcome:'issued', runId:'k6-fixture', screeningId:'refund',
            buyerId:'k6-fixture-refund_prep-' + fixtureId, reservationId:'reservation-' + fixtureId,
            quantity:19, issuedQuantity:19, validQuantity:19, cancellationDeadline:'2026-12-10T09:02:00Z',
        })));
    };
    const fixture = harness(true, () => assert.fail('initialization must not send requests'), false,
        {...baseEnv, PERIODIC_FIXTURES:'/work/refund-fixtures.json'});
    try {
        const scenario = await fixture.load();
        scenario.setup();
        assert.equal(scenario.options.scenarios.normal.duration, '75000ms');
        assert.equal(scenario.options.scenarios.normal.rate, 3);
        assert.equal(scenario.options.scenarios.refunds.exec, 'periodicRefunds');
        const summary = JSON.parse(scenario.handleSummary({state:{testRunDurationMs:0}, metrics:{}})['stage1-summary.json']);
        assert.equal(summary.mode, 'endurance');
        assert.equal(summary.durationMs, 110000);
        assert.equal(summary.adaptivePolling, true);
        assert.equal(summary.planned.stable.normalPurchases, 135);
        assert.equal(summary.preIssuedFixtures, 24);
    } finally {
        fixture.close();
        globalThis.open = originalOpen;
    }
});

test('server hints drive the queue only, and an uncertain poll replays once then observes the same entry', async () => {
    let polls = 0;
    const anchor = Date.parse('2026-12-10T09:00:00Z');
    const fixture = harness(true, ({method, url, at}) => {
        const waiting = {entryId:'entry', status:'WAITING', observedAt:new Date(anchor + at).toISOString(),
            queueExpiresAt:new Date(anchor + at + 30000).toISOString()};
        if (url.endsWith('/queue-entries')) {
            return {data:{entry:{...waiting, nextPollAfterMs:1000}, queueToken:'token'}};
        }
        if (method === 'GET') {
            if (at <= 12000) return {data:{...waiting, nextPollAfterMs:1000}};
            return {data:{entryId:'entry', status:'ENDED', reason:'EXPIRED'}};
        }
        polls++;
        if (polls === 1) return {data:{...waiting, nextPollAfterMs:2000}};
        if (polls === 2) return {status:503};
        if (polls === 3) return {status:0};
        return {data:waiting};
    }, false, {SERVER_POLL_HINTS:'true', MEASURE_POLL_BURST:'true', QUEUE_VUS:'10'});
    try {
        const scenario = await fixture.load();
        await scenario.queue();
        const {calls, samples, audits} = fixture.state;
        const sent = calls.filter(call => call.url.endsWith('/poll'));
        assert.deepEqual(sent.slice(0, 5).map(call => call.at), [5000, 7000, 8100, 12000, 17000]);
        assert.equal(sent[1].body, sent[2].body);
        assert.equal(sent[1].headers['Idempotency-Key'], sent[2].headers['Idempotency-Key']);
        assert.equal(calls.find(call => call.method === 'GET').url, sent[1].url.replace('/poll', ''));
        assert.equal(calls.filter(call => call.url.endsWith('/queue-entries')).length, 1);
        assert.equal(samples.filter(sample => sample.name === 'queue_poll_sent').length, sent.length - 1);
        assert.equal(samples.filter(sample => sample.name === 'server_poll_replay').length, 1);
        const bucketRow = audits.find(audit => audit.type === 'queue_poll_buckets');
        assert.deepEqual(bucketRow.counts.slice(0, 121).flatMap((count, i) => count ? [[i, count]] : []),
            [[50, 1], [70, 1], [81, 1], [120, 1]]);
        assert.equal(bucketRow.counts.reduce((sum, count) => sum + count, 0), sent.length);
        const summary = JSON.parse(scenario.handleSummary({state:{testRunDurationMs:185000}, metrics:{}})['stage1-summary.json']);
        assert.equal(summary.serverPollHints, true);
        assert.equal(summary.measurePollBurst, true);
    } finally {
        fixture.close();
    }
});

test('split purchase waits for preparation, replays wire loss, then purchases with fresh observations', async () => {
    let polls = 0;
    const fixture = harness(true, ({method, url}) => {
        if (url.endsWith('/queue-entries')) {
            return {data: {entry: {entryId: 'entry', status: 'WAITING'}, queueToken: 'token'}};
        }
        if (url.endsWith('/poll')) {
            const status = ['PREPARING', null, 'PREPARATION_CLOSING', 'ADMITTED'][polls++];
            if (status === null) return {status: 0, errorCode: 1212};
            return {data: {entryId: 'entry', status, ...(status === 'ADMITTED' ? {reservationId: 'res'} : {})}};
        }
        if (url.endsWith('/selection')) return {data: {selectionVersion: 1}};
        if (url.endsWith('/holds')) return {data: {orderId: 'order', holdId: 'hold', amountInWon: 20000}};
        if (url.endsWith('/mock/v1/authentications')) return {data: {pgPaymentKey: 'pg'}};
        if (url.endsWith('/payment-attempts')) return {data: {status: 'ISSUED', attemptId: 'attempt'}};
        if (method === 'DELETE') return {};
        return {data: {status: 'ISSUED', orderId: 'order', reservationId: 'res', validQuantity: 2, issuedQuantity: 2}};
    });
    try {
        const scenario = await fixture.load();
        fixture.state.now += 25000;
        scenario.normal();
        const {calls, audits, samples} = fixture.state;
        const observations = calls.filter(call => call.url.endsWith('/poll'));
        assert.deepEqual(observations.map(call => call.at), [25000, 30000, 35000, 40000]);
        const keys = observations.map(call => call.headers['Idempotency-Key']);
        assert.deepEqual(keys, ['k6-fixture-normal-0-poll-0', 'k6-fixture-normal-0-poll-1',
            'k6-fixture-normal-0-poll-1', 'k6-fixture-normal-0-poll-2']);
        assert.equal(observations[1].body, observations[2].body);
        assert.equal(calls.find(call => call.url.endsWith('/selection')).at, 40000);
        assert.equal(calls.find(call => call.url.endsWith('/mock/v1/authentications')).url,
            'http://127.0.0.1:18184/mock/v1/authentications');
        assert.equal(calls.find(call => call.url.endsWith('/payment-attempts')).url,
            'http://127.0.0.1:18180/api/v1/reservations/res/payment-attempts');
        const purchase = audits.find(event => event.type === 'purchase');
        assert.equal(purchase.outcome, 'issued');
        assert.equal(purchase.originPhase, 'warmup');
        assert.equal(purchase.paymentSubmissionPhase, 'stable');
        const submissions = samples.filter(sample => sample.name === 'purchase_payment_submitted');
        assert.deepEqual(submissions.map(sample => [sample.tags.phase, sample.tags.origin_phase]), [['stable', 'warmup']]);
        assert.ok(samples.some(sample => sample.name === 'workload_http_connection_refused'));
        assert.ok(scenario.options.thresholds['queue_poll_completed{phase:stable,queue_path:pending}']);
    } finally {
        fixture.close();
    }
});

async function prepaymentFaults(stage3, trace) {
    const fixture = harness(stage3, ({url, method, headers}) => {
        const lastBuyer = headers['X-Buyer-Id'].endsWith('-2');
        if (url.endsWith('/queue-entries')) {
            return {data: {entry: {entryId: 'entry', status: lastBuyer ? 'WAITING' : 'ADMITTED',
                reservationId: lastBuyer ? undefined : 'res'}, queueToken: 'privateToken'}};
        }
        if (url.endsWith('/poll')) return {data: {entryId: 'entry', status: 'ENDED'}};
        if (url.endsWith('/selection')) return {data: {selectionVersion: 1}};
        if (url.endsWith('/holds')) return {data: {orderId: 'order', holdId: 'hold', amountInWon: 20000}};
        if (url.endsWith('/mock/v1/authentications')) return {status: 0, errorCode: 1212, elapsedMs: 2};
        if (url.endsWith('/abandonment')) return {status: 0, errorCode: 1212, elapsedMs: 3};
        if (method === 'DELETE') return {status: 503, data: {code: 'UNAVAILABLE', secret: 'privateBody'}, elapsedMs: 7};
        assert.fail('unexpected request: ' + url);
    }, trace);
    try {
        const scenario = await fixture.load();
        for (let buyer = 0; buyer < 3; buyer++) {
            fixture.exec.scenario.iterationInTest = buyer;
            scenario.normal();
        }
        return fixture.state;
    } finally {
        fixture.close();
    }
}

test('split trace bounds refusal records by destination and route, and records existing cleanup results', async () => {
    const {audits, calls} = await prepaymentFaults(true, true);
    const refusals = audits.filter(event => event.type === 'client_transport_refusal');
    assert.deepEqual(refusals.map(event => [event.route, event.destinationPort, event.method, event.k6ErrorCode]), [
        ['purchase_authenticate', 18184, 'POST', 1212],
        ['purchase_abandon', 18180, 'POST', 1212],
    ]);
    assert.ok(refusals.every(event => event.vu === 1 && event.httpClass === 'transport' && event.httpStatus === 0));
    assert.equal(Date.parse(refusals[0].receivedAt) - Date.parse(refusals[0].sentAt), 2);
    assert.equal(calls.filter(call => call.url.endsWith('/mock/v1/authentications')).length, 4);
    const cleanup = audits.filter(event => event.type === 'purchase_cleanup');
    assert.deepEqual(cleanup.map(event => [event.route, event.method, event.httpStatus, event.resultCode]), [
        ['purchase_abandon', 'POST', 0, undefined],
        ['purchase_abandon', 'POST', 0, undefined],
        ['purchase_withdraw', 'DELETE', 503, 'UNAVAILABLE'],
    ]);
    assert.deepEqual(cleanup.map(event => event.buyerId),
        ['k6-fixture-normal-0', 'k6-fixture-normal-1', 'k6-fixture-normal-2']);
    assert.ok(cleanup.every(event => event.entryId === 'entry' && event.requestId && event.destinationPort === 18180));
    assert.equal(cleanup[0].reservationId, 'res');
    assert.equal(cleanup[2].reservationId, undefined);
    assert.equal(Date.parse(cleanup[2].receivedAt) - Date.parse(cleanup[2].sentAt), 7);
    assert.equal(calls.filter(call => call.method === 'DELETE' || call.url.endsWith('/abandonment')).length, 3);
    assert.doesNotMatch(JSON.stringify([...refusals, ...cleanup]), /privateToken|privateBody|headers|body/);
});

test('diagnostic mode preserves purchase requests, metrics, timing, and normal audit output', async () => {
    const traced = await prepaymentFaults(true, true);
    const defaultRun = await prepaymentFaults(true, false);
    const legacy = await prepaymentFaults(false, true);
    const diagnostic = event => ['client_transport_refusal', 'purchase_cleanup'].includes(event.type);
    assert.deepEqual(defaultRun.calls, traced.calls);
    assert.deepEqual(defaultRun.samples, traced.samples);
    assert.deepEqual(defaultRun.sleeps, traced.sleeps);
    assert.deepEqual(defaultRun.audits, traced.audits.filter(event => !diagnostic(event)));
    assert.ok(defaultRun.audits.every(event => !diagnostic(event)));
    assert.ok(legacy.audits.every(event => !diagnostic(event)));
});

test('split queue keeps the shared cadence and records successful preparation responses as pending', async () => {
    let refusedPolls = 0;
    const fixture = harness(true, ({headers, method, url}) => {
        const entryId = headers['X-Buyer-Id'];
        if (method === 'POST' && url.endsWith('/queue-entries')) {
            return {data: {entry: {entryId, status: 'WAITING'}, queueToken: 'token'}};
        }
        if (entryId === 'k6-fixture-q-0' && url.endsWith('/poll') && refusedPolls++ < 2) {
            return {status: 0, errorCode: 1212};
        }
        return {data: {entryId, status: method === 'GET' ? 'ENDED' : 'PREPARING'}};
    }, true);
    try {
        const scenario = await fixture.load();
        await scenario.queue();
        const {audits, calls, samples} = fixture.state;
        assert.equal(audits.filter(event => event.type === 'stage2_clock').length, 1);
        assert.ok(samples.some(sample => sample.name === 'queue_poll_completed'
            && sample.tags.phase === 'stable' && sample.tags.queue_path === 'pending'));
        assert.ok(!samples.some(sample => sample.name === 'queue_poll_completed' && sample.tags.queue_path === 'waiting'));
        const firstBuyer = calls.filter(call => call.headers['X-Buyer-Id'] === 'k6-fixture-q-0' && call.url.endsWith('/poll'));
        assert.deepEqual(firstBuyer.slice(0, 3).map(call => call.at), [5000, 10000, 15000]);
        const refusal = audits.filter(event => event.type === 'client_transport_refusal');
        assert.equal(refusal.length, 1);
        assert.deepEqual([refusal[0].route, refusal[0].destinationPort, refusal[0].sentAt],
            ['queue_poll', 18180, '2026-12-10T09:00:05.000Z']);
    } finally {
        fixture.close();
    }
});

test('legacy purchase polls WAITING twice with its existing half-second cadence', async () => {
    let polls = 0;
    const fixture = harness(false, ({url}) => {
        if (url.endsWith('/queue-entries')) {
            return {data: {entry: {entryId: 'entry', status: 'WAITING'}, queueToken: 'token'}};
        }
        if (url.endsWith('/poll')) {
            return {data: {entryId: 'entry', status: polls++ === 0 ? 'WAITING' : 'ENDED'}};
        }
        return {};
    });
    try {
        const scenario = await fixture.load();
        scenario.normal();
        assert.deepEqual(fixture.state.calls.filter(call => call.url.endsWith('/poll')).map(call => call.at), [0, 500]);
        assert.equal(scenario.options.thresholds['queue_poll_completed{phase:stable,queue_path:pending}'], undefined);
    } finally {
        fixture.close();
    }
});
