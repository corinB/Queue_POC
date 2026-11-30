import assert from 'node:assert/strict';
import { execFile, spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { closeSync, openSync } from 'node:fs';
import { access, mkdtemp, readFile, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { setTimeout as delay } from 'node:timers/promises';
import { createInterface } from 'node:readline';
import { parseArgs } from 'node:util';
import { startApprovalProxy } from '../approval/approval-proxy.mjs';
import { startRedisReplyProxy } from './redis-reply-proxy.mjs';

const root = fileURLToPath(new URL('../../../', import.meta.url));
const services = { 'ticket-availability': 28381, booking: 28382, payments: 28383, 'fake-pg': 28384 };
const { values } = parseArgs({ options: {
    java: { type: 'string', default: 'java' },
    ...Object.fromEntries(Object.keys(services).map(name => [name + '-jar', {
        type: 'string', default: join(root, name, 'build', 'libs', name + '-0.0.1-SNAPSHOT.jar')
    }]))
} });
const project = 'checkout-release-verify-' + randomUUID().slice(0, 8);
const compose = fileURLToPath(new URL('./compose.yaml', import.meta.url));
const output = await mkdtemp(join(tmpdir(), 'checkout-release-verification-'));
const evidence = { project, services, cases: {} };
const children = [];
const proxies = [];
const url = service => 'http://127.0.0.1:' + services[service];

function docker(args, input) {
    return new Promise((resolve, reject) => {
        const child = execFile('docker', ['compose', '-f', compose, '-p', project, ...args],
            { timeout: 150_000 }, (error, stdout, stderr) => {
                if (error) reject(new Error(args.join(' ') + ' failed\n' + stdout + stderr, { cause: error }));
                else resolve(stdout.trimEnd());
            });
        child.stdin.on('error', () => {});
        child.stdin.end(input);
    });
}

async function http(base, method, path, headers = {}, payload) {
    const response = await fetch(base + path, {
        method, headers: payload ? { ...headers, 'Content-Type': 'application/json' } : headers,
        body: payload && JSON.stringify(payload), signal: AbortSignal.timeout(9_000)
    });
    const raw = await response.text();
    return { status: response.status, location: response.headers.get('location'), body: raw ? JSON.parse(raw) : null };
}

async function eventually(label, operation, timeout = 20_000) {
    const deadline = Date.now() + timeout;
    do {
        const result = await operation();
        if (result) return result;
        await delay(100);
    } while (Date.now() < deadline);
    throw new Error('Timed out waiting for ' + label);
}

function startJvm(name, options, jvmOptions = [], label = name) {
    const log = openSync(join(output, label + '.log'), 'w');
    try {
        const jvm = spawn(values.java, [...jvmOptions, '-jar', values[name + '-jar'], '--server.address=127.0.0.1',
            '--server.port=' + services[name], ...options], { stdio: ['ignore', log, log], windowsHide: true });
        const exited = once(jvm, 'exit');
        children.push({ jvm, exited });
        // The rejection is consumed by awaitReady; keep it handled during concurrent startup.
        exited.catch(() => {});
        return { name, jvm, exited };
    } finally {
        closeSync(log);
    }
}

function awaitReady({ name, jvm, exited }) {
    return eventually(name + ' actuator', async () => {
        if (!jvm.pid || jvm.exitCode !== null || jvm.signalCode !== null) {
            const [code, signal] = await exited;
            throw new Error(name + ' exited (' + (code ?? signal) + '). See ' + output);
        }
        const response = await http(url(name), 'GET', '/actuator/health').catch(() => null);
        return response?.status === 200 && response.body.status === 'UP';
    }, 70_000);
}

const redis = (...args) => docker(['exec', '-T', 'redis', 'redis-cli', '--raw', ...args]);
const sql = (statement, database = 'ticket_availability') => docker(['exec', '-T', 'postgres', 'psql',
    '-XAt', '-v', 'ON_ERROR_STOP=1', '-U', 'postgres', '-d', database, '-c', statement]);
const quote = value => "'" + value.replaceAll("'", "''") + "'";
const admissionKey = id => 'booking:screening:' + id + ':admission';
const pgApprovalPrefix = payment => '/internal/v1/transactions/' + payment + '/approvals/';

async function preparePurchase(screeningId) {
    const buyer = randomUUID();
    const booking = url('booking');
    const headers = { 'X-Buyer-Id': buyer };
    const joined = await http(booking, 'POST', '/api/v1/screenings/' + screeningId + '/queue-entries',
        { ...headers, 'Idempotency-Key': randomUUID() });
    assert.equal(joined.status, 201, JSON.stringify(joined));
    const { entry, queueToken } = joined.body;
    const admitted = await eventually('booking admission', async () => {
        const poll = await http(booking, 'POST', '/api/v1/queue-entries/' + entry.entryId + '/poll',
            { ...headers, 'X-Queue-Token': queueToken, 'Idempotency-Key': randomUUID() },
            { requestedAt: new Date().toISOString() });
        assert.equal(poll.status, 200, JSON.stringify(poll));
        return poll.body.status === 'ADMITTED' && poll.body;
    });
    const path = '/api/v1/reservations/' + admitted.reservationId;
    const availability = url('ticket-availability');
    const selection = await http(availability, 'PUT', path + '/selection',
        { ...headers, 'Idempotency-Key': randomUUID() }, { quantity: 2, expectedSelectionVersion: 0 });
    assert.equal(selection.status, 200, JSON.stringify(selection));
    const hold = await http(availability, 'POST', path + '/holds',
        { ...headers, 'Idempotency-Key': randomUUID() }, { selectionVersion: selection.body.selectionVersion });
    assert.equal(hold.status, 201, JSON.stringify(hold));
    const { orderId, holdId, amountInWon } = hold.body;
    const authenticated = await http(url('fake-pg'), 'POST', '/mock/v1/authentications',
        { ...headers, 'Idempotency-Key': randomUUID() }, { orderId, amountInWon });
    assert.equal(authenticated.status, 201, JSON.stringify(authenticated));
    const { pgPaymentKey } = authenticated.body;
    const paymentHeaders = { ...headers, 'Idempotency-Key': randomUUID() };
    return {
        screeningId, orderId, holdId, pgPaymentKey, buyer, entryId: entry.entryId, reservationId: admitted.reservationId,
        submit: () => http(availability, 'POST', path + '/payment-attempts', paymentHeaders, { pgPaymentKey }),
        abandon: () => http(availability, 'POST', path + '/abandonment', { ...headers, 'Idempotency-Key': randomUUID() }),
        reservation: () => http(availability, 'GET', path, headers)
    };
}

async function publishSchedules(count) {
    const now = Date.now();
    const schedules = Array.from({ length: count }, () => ({
        eventId: randomUUID(), eventType: 'ScreeningScheduled', schemaVersion: 1, screeningId: randomUUID(),
        occurredAt: new Date(now).toISOString(), totalAllocation: 10,
        opensAt: new Date(now - 5000).toISOString(), closesAt: new Date(now + 900_000).toISOString(),
        startsAt: new Date(now + 4500_000).toISOString()
    }));
    await docker(['exec', '-T', 'kafka', '/opt/kafka/bin/kafka-console-producer.sh',
        '--bootstrap-server', 'kafka:19092', '--topic', 'screenings.v1', '--property', 'parse.key=true',
        '--property', 'key.separator==', '--sync'],
    schedules.map(event => event.screeningId + '=' + JSON.stringify(event) + '\n').join(''));
    return Promise.all(schedules.map(async ({ screeningId }) => {
        await eventually('booking and availability screening projections', async () => {
            const [capacity, response] = await Promise.all([redis('HGET', admissionKey(screeningId), 'capacity'),
                http(url('ticket-availability'), 'GET', '/internal/v1/screenings/' + screeningId + '/readiness')]);
            return capacity === '1' && response.status === 200 && response.body.status === 'READY';
        });
        return screeningId;
    }));
}

const workKey = entryId => 'booking:checkout-release:work:' + entryId;
const pendingKey = 'booking:checkout-release:pending';
const db = name => ['--spring.datasource.url=jdbc:postgresql://127.0.0.1:25472/' + name,
    '--spring.datasource.username=postgres', '--spring.datasource.password=checkout-release-verification'];
const broker = ['--spring.data.redis.host=127.0.0.1', '--spring.kafka.bootstrap-servers=127.0.0.1:29094',
    '--ticketing.admission.checkout-capacity=1'];

async function startAvailability(proxy, label, debug = false) {
    const jvm = startJvm('ticket-availability', [...broker, ...db('ticket_availability'),
        '--spring.data.redis.port=' + proxy.port, '--ticketing.admission.mode=split',
        '--ticketing.payments.base-url=' + url('payments'),
        '--ticketing.recovery.delay-ms=500', '--ticketing.checkout-release.registration-delay-ms=500'],
    debug ? ['-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:0'] : [], label);
    await awaitReady(jvm);
    return jvm;
}

async function attachReleaseGate(label) {
    const log = join(output, label + '.log');
    const port = await eventually('availability debugger port', async () =>
        (await readFile(log, 'utf8')).match(/Listening for transport dt_socket at address: (\d+)/)?.[1]);
    const helper = spawn(values.java, ['--add-modules', 'jdk.jdi',
        fileURLToPath(new URL('./ReleaseGate.java', import.meta.url)), port],
    { stdio: ['ignore', 'pipe', 'inherit'], windowsHide: true });
    const exited = once(helper, 'exit');
    exited.catch(() => {});
    children.push({ jvm: helper, exited });
    const events = new Set();
    createInterface({ input: helper.stdout }).on('line', event => events.add(event));
    async function waitFor(event) {
        return eventually('debugger ' + event, () => {
            assert.equal(helper.exitCode, null, 'JDI helper exited before ' + event);
            return events.has(event);
        });
    }
    await waitFor('READY');
    return () => waitFor('BEFORE_REDIS');
}

async function state(purchase) {
    const entry = quote(purchase.entryId);
    const screening = quote(purchase.screeningId);
    const [rawDb, rawRedis, score, slots, stock] = await Promise.all([
        sql(`SELECT json_build_object(
            'work', (SELECT row_to_json(w) FROM checkout_release_work w WHERE entry_id=${entry}),
            'reservation', (SELECT state::json FROM reservation_state WHERE entry_id=${entry}),
            'sold', (SELECT sold_quantity FROM screening_stock WHERE screening_id=${screening}),
            'sales', (SELECT coalesce(json_agg(s), '[]') FROM screening_sale s WHERE screening_id=${screening}))`),
        redis('GET', workKey(purchase.entryId)),
        redis('ZSCORE', pendingKey, purchase.entryId),
        redis('HGET', admissionKey(purchase.screeningId), 'checkoutCount'),
        redis('HMGET', 'ticket:screening:' + purchase.screeningId + ':stock', 'available', 'held')
    ]);
    return { ...JSON.parse(rawDb), projected: rawRedis ? JSON.parse(rawRedis) : null, score,
        slots: Number(slots), stock: stock.split(/\r?\n/).map(Number) };
}

function assertCommitted(purchase, current, outcome) {
    const { work, sales } = current;
    assert.ok(work, 'missing committed checkout_release_work row');
    assert.ok(work.event_id && work.occurred_at);
    assert.equal(work.entry_id, purchase.entryId);
    assert.equal(work.screening_id, purchase.screeningId);
    assert.equal(work.buyer_id, purchase.buyer);
    assert.equal(work.reservation_id, purchase.reservationId);
    assert.equal(work.order_id, purchase.orderId);
    assert.equal(work.outcome, outcome);
    assert.equal(current.slots, 1, '3-3 registration leaves booking checkout capacity occupied');
    if (outcome === 'SOLD') {
        assert.equal(current.sold, 2);
        assert.equal(sales.length, 1);
        assert.equal(sales[0].hold_id, purchase.holdId);
        assert.equal(sales[0].reservation_id, purchase.reservationId);
        assert.equal(sales[0].quantity, 2);
        assert.equal(sales[0].restored, false);
    } else {
        assert.equal(current.reservation.status, 'ABANDONED');
        assert.equal(current.sold, 0);
        assert.deepEqual(sales, []);
    }
}

function assertProjection(current) {
    const { work, projected } = current;
    assert.ok(projected);
    assert.ok(work.registered_at);
    assert.equal(Number(current.score), Date.parse(work.occurred_at), 'registration is discoverable in commit-time order');
    assert.equal(projected.entryId, work.entry_id);
    assert.equal(projected.screeningId, work.screening_id);
    assert.equal(projected.buyerId, work.buyer_id);
    assert.equal(projected.reservationId, work.reservation_id);
    assert.equal(projected.orderId, work.order_id);
    assert.equal(projected.eventId, work.event_id);
    assert.equal(Date.parse(projected.occurredAt), Date.parse(work.occurred_at));
    assert.equal(projected.outcome, work.outcome);
}

function countPgApprovals(pg, purchase, expected) {
    const calls = pg.traffic.filter(call => call.method === 'PUT' && call.path.startsWith(pgApprovalPrefix(purchase.pgPaymentKey)));
    assert.equal(calls.length, expected, JSON.stringify(calls));
    return calls;
}

async function awaitRecovered(purchase, outcome) {
    const current = await eventually('registered release and recovered purchase ' + purchase.entryId, async () => {
        const snapshot = await state(purchase);
        const issued = outcome === 'SOLD' ? 2 : 0;
        return snapshot.work?.registered_at && snapshot.projected && snapshot.reservation.issuedQuantity === issued && snapshot;
    });
    assertCommitted(purchase, current, outcome);
    assertProjection(current);
    assert.deepEqual(current.stock, outcome === 'SOLD' ? [8, 0] : [10, 0]);
    const publicView = await purchase.reservation();
    assert.equal(publicView.status, 200);
    assert.equal(publicView.body.status, outcome === 'SOLD' ? 'ISSUED' : 'ABANDONED');
    assert.equal(publicView.body.issuedQuantity, outcome === 'SOLD' ? 2 : 0);
    return current;
}

async function restart(screeningId, outcome, owner, label, redisProxy, pg) {
    const { jvm, exited } = owner;
    const purchase = await preparePurchase(screeningId);
    const beforeRedis = await attachReleaseGate(label);
    // The suspended process may stop before or after writing the buyer's HTTP response.
    const submitted = (outcome === 'SOLD' ? purchase.submit() : purchase.abandon()).catch(error => ({ error: String(error) }));
    evidence.cases[label] = { oldPid: jvm.pid };
    submitted.then(reply => { evidence.cases[label].submitted = reply; });
    try {
        await beforeRedis();
    } catch (error) {
        evidence.cases[label].lastObserved = await state(purchase);
        throw error;
    }
    const before = await state(purchase);
    evidence.cases[label].before = before;
    assertCommitted(purchase, before, outcome);
    assert.equal(before.work.registered_at, null);
    assert.equal(before.projected, null);
    assert.equal(before.score, '');
    assert.equal(jvm.kill('SIGKILL'), true);
    const [code, signal] = await exited;
    assert.equal(signal, 'SIGKILL');
    const stopped = await state(purchase);
    assert.deepEqual(stopped, before);
    const replacement = await startAvailability(redisProxy, label + '-restarted');
    assert.notEqual(replacement.jvm.pid, jvm.pid);
    const recovered = await awaitRecovered(purchase, outcome);
    assert.deepEqual({ ...recovered.work, registered_at: null }, before.work);
    Object.assign(evidence.cases[label], { submitted: await submitted, code, signal, stopped,
        newPid: replacement.jvm.pid, recovered, pgApprovals: countPgApprovals(pg, purchase, outcome === 'SOLD' ? 1 : 0) });
    console.log('PASS ' + outcome + ' SIGKILL after DB commit, before Redis registration; recovered without buyer retry');
    return replacement;
}

async function responseLoss(screeningId, redisProxy, pg) {
    const purchase = await preparePurchase(screeningId);
    const fault = redisProxy.dropReplyForKey(workKey(purchase.entryId));
    const submitted = purchase.submit();
    submitted.catch(() => {});
    const lost = await Promise.race([fault.entered, delay(10_000, null, { ref: false })]);
    assert.equal(lost?.responseLost, true, 'Redis registration did not reach its fault window');
    assert.equal(lost.response, ':1');
    const applied = await state(purchase);
    assertCommitted(purchase, applied, 'SOLD');
    assert.equal(applied.projected.eventId, applied.work.event_id);
    assert.ok(applied.score !== '');
    const first = await submitted;
    assert.ok([200, 202].includes(first.status), JSON.stringify(first));
    const recovered = await awaitRecovered(purchase, 'SOLD');
    assert.deepEqual(recovered.projected, applied.projected);
    assert.equal(recovered.score, applied.score);
    assert.ok(fault.calls.slice(fault.calls.indexOf(lost) + 1).some(call => call.response === ':1'),
        'registration was not acknowledged on a same-key Redis retry');
    evidence.cases.responseLoss = { first, lost, calls: fault.calls, applied, recovered,
        pgApprovals: countPgApprovals(pg, purchase, 1) };
    console.log('PASS Redis executed registration, response was dropped, original registration was acknowledged on retry');
}

async function issuanceFailure(screeningId, pg) {
    const purchase = await preparePurchase(screeningId);
    await sql(`CREATE FUNCTION block_test_issuance() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            IF NEW.reservation_id = ${quote(purchase.reservationId)} AND (NEW.state::json ->> 'issuedQuantity')::int > 0 THEN
                RAISE EXCEPTION 'test: issuance write rejected for %', NEW.reservation_id;
            END IF;
            RETURN NEW;
        END $$;
        CREATE TRIGGER block_test_issuance BEFORE UPDATE ON reservation_state
        FOR EACH ROW EXECUTE FUNCTION block_test_issuance();`);
    const first = await purchase.submit();
    assert.equal(first.status, 202, JSON.stringify(first));
    const blocked = await eventually('Redis registration during issuance DB failure', async () => {
        const snapshot = await state(purchase);
        return snapshot.work?.registered_at && snapshot.projected && snapshot;
    });
    assertCommitted(purchase, blocked, 'SOLD');
    assertProjection(blocked);
    assert.equal(blocked.reservation.issuedQuantity, 0);
    assert.equal((await purchase.reservation()).body.status, 'ISSUANCE_PENDING');
    const failure = 'test: issuance write rejected for ' + purchase.reservationId;
    assert.ok((await docker(['logs', 'postgres'])).includes(failure));
    await sql('DROP TRIGGER block_test_issuance ON reservation_state; DROP FUNCTION block_test_issuance()');
    const recovered = await awaitRecovered(purchase, 'SOLD');
    assert.deepEqual(recovered.work, blocked.work);
    assert.deepEqual(recovered.sales, blocked.sales);
    evidence.cases.issuanceFailure = { first, blocked, failure, recovered, pgApprovals: countPgApprovals(pg, purchase, 1) };
    console.log('PASS issuance database failure with Redis registration; recovered two tickets from original sale');
}

console.log('Evidence: ' + output + '\nCompose project: ' + project);
let composeStarted = false;
try {
    await Promise.all(Object.keys(services).map(name => access(values[name + '-jar'])));
    composeStarted = true;
    await docker(['up', '-d', '--wait', '--wait-timeout', '120']);
    await sql('CREATE DATABASE payments');
    const pg = await startApprovalProxy(url('fake-pg'));
    const redisProxy = await startRedisReplyProxy(26409);
    proxies.push(pg, redisProxy);
    evidence.pgTraffic = pg.traffic;
    await Promise.all([
        startJvm('fake-pg', []),
        startJvm('payments', [...db('payments'), '--payments.approval.mode=inline',
            '--payments.pg.base-url=' + pg.url, '--payments.pg.call-timeout=1s', '--payments.work.interval-ms=2000']),
        startJvm('booking', [...broker, '--spring.data.redis.port=26409',
            '--ticket.availability.base-url=' + url('ticket-availability'),
            '--booking.checkout-release.kafka.enabled=false', '--booking.checkout-release.poll-delay-ms=3600000'])
    ].map(awaitReady));
    const soldLabel = 'availability-before-sold';
    const sold = await startAvailability(redisProxy, soldLabel, true);
    const screenings = await publishSchedules(4);
    const recovered = await restart(screenings[0], 'SOLD', sold, soldLabel, redisProxy, pg);
    recovered.jvm.kill();
    await recovered.exited;
    const abandonedLabel = 'availability-before-abandoned';
    const abandoned = await startAvailability(redisProxy, abandonedLabel, true);
    await restart(screenings[1], 'ABANDONED', abandoned, abandonedLabel, redisProxy, pg);
    await responseLoss(screenings[2], redisProxy, pg);
    await issuanceFailure(screenings[3], pg);
} catch (error) {
    evidence.failure = error.stack;
    throw error;
} finally {
    for (const proxy of proxies) proxy.close();
    await Promise.all(children.filter(({ jvm }) => jvm.pid && jvm.exitCode === null && jvm.signalCode === null)
        .map(({ jvm, exited }) => { jvm.kill(); return exited; }));
    try {
        if (composeStarted) await docker(['down', '--volumes', '--remove-orphans']);
    } catch (error) {
        evidence.cleanupFailure = error.stack;
        console.error('Cleanup of ' + project + ' failed', error);
        process.exitCode = 1;
    } finally {
        await writeFile(join(output, 'evidence.json'), JSON.stringify(evidence, null, 2) + '\n');
    }
}
