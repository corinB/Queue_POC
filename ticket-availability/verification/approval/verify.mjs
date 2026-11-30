import assert from 'node:assert/strict';
import { execFile, spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { closeSync, openSync } from 'node:fs';
import { access, mkdtemp, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { setTimeout as delay } from 'node:timers/promises';
import { parseArgs } from 'node:util';
import { startApprovalProxy } from './approval-proxy.mjs';

const root = fileURLToPath(new URL('../../../', import.meta.url));
const services = { 'ticket-availability': 28281, booking: 28282, payments: 28283, 'fake-pg': 28284 };
const { values } = parseArgs({ options: {
    java: { type: 'string', default: 'java' },
    'normal-only': { type: 'boolean', default: false },
    ...Object.fromEntries(Object.keys(services).map(name => [name + '-jar', {
        type: 'string', default: join(root, name, 'build', 'libs', name + '-0.0.1-SNAPSHOT.jar')
    }]))
} });
const project = 'approval-verify-' + randomUUID().slice(0, 8);
const compose = fileURLToPath(new URL('./compose.yaml', import.meta.url));
const output = await mkdtemp(join(tmpdir(), 'approval-verification-'));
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

function startJvm(name, options) {
    const log = openSync(join(output, name + '.log'), 'w');
    try {
        const jvm = spawn(values.java, ['-jar', values[name + '-jar'], '--server.address=127.0.0.1',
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
const approvalPrefix = order => '/internal/v1/payments/' + order + '/approval-attempts/';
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
        screeningId, orderId, holdId, pgPaymentKey, reservationId: admitted.reservationId,
        submit: () => http(availability, 'POST', path + '/payment-attempts', paymentHeaders, { pgPaymentKey }),
        read: statusUrl => http(availability, 'GET', statusUrl, headers),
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

async function state(purchase) {
    const screening = quote(purchase.screeningId);
    const [stock, protectingAttempt, checkoutCount, sales, receipts] = await Promise.all([
        redis('HMGET', 'ticket:screening:' + purchase.screeningId + ':stock', 'total', 'available', 'held'),
        redis('HGET', 'ticket:hold:' + purchase.holdId, 'protectingAttempt'),
        redis('HGET', admissionKey(purchase.screeningId), 'checkoutCount'),
        sql(`SELECT json_build_object('sold', sold_quantity, 'sales',
            (SELECT coalesce(json_agg(json_build_object('hold', hold_id, 'reservation', reservation_id,
                'quantity', quantity, 'restored', restored)), '[]') FROM screening_sale WHERE screening_id=${screening}))
            FROM screening_stock WHERE screening_id=${screening}`),
        sql(`SELECT coalesce(json_agg(payload::json), '[]') FROM payment_receipt
            WHERE kind='APPROVAL' AND order_id=${quote(purchase.orderId)}`, 'payments')
    ]);
    return { stock: stock.split(/\r?\n/).map(Number), protectingAttempt, checkoutCount: Number(checkoutCount),
        ...JSON.parse(sales), receipts: JSON.parse(receipts) };
}

function assertPending(reply, purchase) {
    assert.equal(reply.status, 202, JSON.stringify(reply));
    assert.equal(reply.body.nextAction, 'POLL');
    assert.ok(reply.body.attemptId);
    assert.equal(reply.body.orderId, purchase.orderId);
    assert.equal(reply.location, '/api/v1/reservations/' + purchase.reservationId + '/payment-attempts/' + reply.body.attemptId);
    assert.equal(reply.body.statusUrl, reply.location);
}

function assertIssued(reply, purchase) {
    assert.equal(reply.status, 200, JSON.stringify(reply));
    assert.equal(reply.body.status, 'ISSUED', JSON.stringify(reply));
    assert.equal(reply.body.issuedQuantity, 2);
    assert.equal(reply.body.orderId, purchase.orderId);
}

async function assertCommitted(purchase, attemptId) {
    const committed = await state(purchase);
    assert.deepEqual(committed.stock, [10, 8, 0]);
    assert.equal(committed.checkoutCount, 1, '3-2 keeps the split booking slot');
    assert.equal(committed.sold, 2);
    assert.deepEqual(committed.sales, [{ hold: purchase.holdId, reservation: purchase.reservationId,
        quantity: 2, restored: false }]);
    assert.equal(committed.receipts.length, 1);
    assert.equal(committed.receipts[0].status, 'APPROVED');
    assert.equal(committed.receipts[0].request.id, attemptId);
    assertIssued(await purchase.reservation(), purchase);
    return committed;
}

function trace(purchase, payments, pg, attemptId) {
    const approvals = payments.traffic.filter(call => call.path.startsWith(approvalPrefix(purchase.orderId)));
    assert.ok(approvals.every(call => call.path === approvalPrefix(purchase.orderId) + attemptId));
    assert.equal(approvals.filter(call => call.method === 'PUT').length, 1, JSON.stringify(approvals));
    const pgApprovals = pg.traffic.filter(call => call.method === 'PUT' && call.path.startsWith(pgApprovalPrefix(purchase.pgPaymentKey)));
    assert.equal(pgApprovals.length, 1, JSON.stringify(pgApprovals));
    assert.equal(pgApprovals[0].upstreamStatus, 200);
    return { approvals, pgApprovals };
}

async function normal(screeningId, payments, pg) {
    const purchase = await preparePurchase(screeningId);
    const reply = await purchase.submit();
    evidence.cases.normal = { reply };
    assertIssued(reply, purchase);
    const { attemptId } = reply.body;
    const committed = await assertCommitted(purchase, attemptId);
    const traffic = trace(purchase, payments, pg, attemptId);
    assert.deepEqual(traffic.approvals.map(call => [call.method, call.upstreamStatus]), [['PUT', 200]]);
    Object.assign(evidence.cases.normal, traffic, { committed });
    console.log('PASS immediate approval: one approval PUT, no approval GET, two tickets');
}

async function recover(purchase, first) {
    const repeated = await eventually('same-key POST recovery', async () => {
        const replay = await purchase.submit();
        assert.equal(replay.body.attemptId, first.body.attemptId);
        if (replay.status === 202) {
            assertPending(replay, purchase);
            assert.equal(replay.location, first.body.statusUrl);
            return null;
        }
        assertIssued(replay, purchase);
        return replay;
    });
    const confirmed = await purchase.read(first.body.statusUrl);
    assertIssued(confirmed, purchase);
    assert.equal(confirmed.body.attemptId, first.body.attemptId);
    return { repeated, confirmed };
}

async function pending(screeningId, payments, pg) {
    const purchase = await preparePurchase(screeningId);
    // Gate both the PG write reply and any approval lookups until protected state is observed.
    const gate = pg.pause(call => call.path.startsWith(pgApprovalPrefix(purchase.pgPaymentKey)));
    const submitted = purchase.submit();
    const [first, pgResult] = await Promise.all([
        submitted, Promise.race([gate.entered, delay(6000, null, { ref: false })])
    ]);
    evidence.cases.pending = { first, pgResult };
    assert.equal(pgResult?.upstreamStatus, 200);
    assert.equal(pgResult.method, 'PUT');
    assertPending(first, purchase);
    const internalPath = approvalPrefix(purchase.orderId) + first.body.attemptId;
    const submittedApproval = payments.traffic.find(call => call.method === 'PUT' && call.path === internalPath);
    evidence.cases.pending.submittedApproval = submittedApproval;
    assert.equal(submittedApproval?.upstreamStatus, 202);
    assert.equal(submittedApproval.upstreamLocation, internalPath);
    const protectedState = await state(purchase);
    evidence.cases.pending.protectedState = protectedState;
    assert.deepEqual(protectedState.stock, [10, 8, 2]);
    assert.equal(protectedState.protectingAttempt, first.body.attemptId);
    assert.equal(protectedState.checkoutCount, 1);
    assert.equal(protectedState.sold, 0);
    assert.deepEqual(protectedState.sales, []);
    assert.equal(protectedState.receipts.length, 1);
    assert.equal(protectedState.receipts[0].request.id, first.body.attemptId);
    assert.notEqual(protectedState.receipts[0].status, 'APPROVED');
    gate.release();
    const recovery = await recover(purchase, first);
    const committed = await assertCommitted(purchase, first.body.attemptId);
    const traffic = trace(purchase, payments, pg, first.body.attemptId);
    assert.ok(traffic.approvals.some(call => call.method === 'GET' && call.upstreamBody?.status === 'APPROVED'));
    Object.assign(evidence.cases.pending, recovery, { committed }, traffic);
    console.log('PASS gated approval: 202 with the original Location, protected hold and slot, same-attempt recovery');
}

async function lostResponse(screeningId, payments, pg) {
    const purchase = await preparePurchase(screeningId);
    const gate = payments.pause(call => call.method === 'PUT' && call.path.startsWith(approvalPrefix(purchase.orderId)));
    const submitted = purchase.submit();
    // Attach a handler while the test waits for committed upstream evidence.
    submitted.catch(() => {});
    const lost = await Promise.race([gate.entered, delay(6000, null, { ref: false })]);
    evidence.cases.lostResponse = { lost };
    assert.equal(lost?.upstreamStatus, 200);
    assert.equal(lost.upstreamBody.status, 'APPROVED');
    const alreadyCommitted = await state(purchase);
    assert.equal(alreadyCommitted.receipts[0].status, 'APPROVED');
    assert.equal(alreadyCommitted.receipts[0].request.id, lost.upstreamBody.attemptId);
    // Withhold the successful PUT response through the client read timeout to prevent EOF retries.
    const first = await submitted;
    gate.release('drop');
    evidence.cases.lostResponse.first = first;
    if (first.status === 202) assertPending(first, purchase);
    else assertIssued(first, purchase);
    assert.equal(first.body.attemptId, lost.upstreamBody.attemptId);
    const recovery = await recover(purchase, first);
    const traffic = trace(purchase, payments, pg, first.body.attemptId);
    assert.ok(traffic.approvals[0].responseLost);
    const lookup = traffic.approvals.find(call => call.method === 'GET' && call.upstreamBody?.status === 'APPROVED');
    assert.ok(lookup, 'lost PUT response must be reconciled by GET for the original attempt');
    const committed = await assertCommitted(purchase, first.body.attemptId);
    Object.assign(evidence.cases.lostResponse, { alreadyCommitted, committed }, recovery, traffic);
    console.log('PASS lost response: upstream persisted approval, one PG PUT, original attempt GET, two tickets');
}

const broker = ['--spring.data.redis.host=127.0.0.1', '--spring.data.redis.port=26389',
    '--spring.kafka.bootstrap-servers=127.0.0.1:29093', '--ticketing.admission.checkout-capacity=1'];
const database = name => ['--spring.datasource.url=jdbc:postgresql://127.0.0.1:25452/' + name,
    '--spring.datasource.username=postgres', '--spring.datasource.password=approval-verification'];

console.log('Evidence: ' + output + '\nCompose project: ' + project);
let composeStarted = false;
try {
    await Promise.all(Object.keys(services).map(name => access(values[name + '-jar'])));
    composeStarted = true;
    await docker(['up', '-d', '--wait', '--wait-timeout', '120']);
    await sql('CREATE DATABASE payments');
    const pg = await startApprovalProxy(url('fake-pg'));
    const payments = await startApprovalProxy(url('payments'));
    proxies.push(pg, payments);
    evidence.pgTraffic = pg.traffic;
    evidence.paymentsTraffic = payments.traffic;
    const jvms = [
        startJvm('fake-pg', []),
        startJvm('payments', [...database('payments'), '--payments.approval.mode=inline',
            '--payments.pg.base-url=' + pg.url, '--payments.pg.call-timeout=1s', '--payments.work.interval-ms=2000']),
        startJvm('ticket-availability', [...broker, ...database('ticket_availability'), '--ticketing.admission.mode=split',
            '--ticketing.payments.base-url=' + payments.url, '--ticketing.recovery.delay-ms=30000']),
        startJvm('booking', [...broker, '--ticket.availability.base-url=' + url('ticket-availability')])
    ];
    await Promise.all(jvms.map(awaitReady));
    const screenings = await publishSchedules(values['normal-only'] ? 1 : 3);
    await normal(screenings[0], payments, pg);
    if (!values['normal-only']) {
        await pending(screenings[1], payments, pg);
        await lostResponse(screenings[2], payments, pg);
    }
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
