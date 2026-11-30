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
import { createServer } from 'node:http';
import { parseArgs } from 'node:util';
import { startApprovalProxy } from '../../../ticket-availability/verification/approval/approval-proxy.mjs';

const root = fileURLToPath(new URL('../../../', import.meta.url));
const services = { 'ticket-availability': 28481, booking: 28485, payments: 28483, 'fake-pg': 28484 };
const ports = { availability: [28481, 28482], booking: [28485, 28486] };
const publicUrl = 'http://127.0.0.1:28480';
const kafkaPort = process.env.ROUTING_VERIFY_KAFKA_PORT ?? '29098';
const { values } = parseArgs({ options: {
    'routes-only': { type: 'boolean', default: false },
    baseline: { type: 'boolean', default: false },
    java: { type: 'string', default: 'java' },
    ...Object.fromEntries(Object.keys(services).map(name => [name + '-jar', {
        type: 'string', default: join(root, name, 'build', 'libs', name + '-0.0.1-SNAPSHOT.jar')
    }]))
} });
const project = 'stage3-routing-verify-' + randomUUID().slice(0, 8);
const compose = fileURLToPath(new URL('./compose.yaml', import.meta.url));
const output = await mkdtemp(join(tmpdir(), 'stage3-routing-verification-'));
const evidence = { project, services, cases: {} };
const children = [];
const proxies = [];
const url = service => 'http://127.0.0.1:' + services[service];

function docker(args, input) {
    return new Promise((resolve, reject) => {
        const child = execFile('docker', ['compose', '-f', compose, '-p', project, ...args],
            { timeout: 150_000, env: { ...process.env, ROUTING_VERIFY_NGINX: join(output, 'nginx.conf') } }, (error, stdout, stderr) => {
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
    const isJson = response.headers.get('content-type')?.includes('json');
    return { status: response.status, upstream: response.headers.get('x-load-upstream'),
        location: response.headers.get('location'), body: raw && isJson ? JSON.parse(raw) : raw || null };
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

function startJvm(name, options, port = services[name], label = name) {
    const log = openSync(join(output, label + '.log'), 'w');
    try {
        const proxied = name === 'booking' || name === 'ticket-availability';
        const bind = proxied ? '0.0.0.0' : '127.0.0.1';
        const jvm = spawn(values.java, ['-Xmx384m', '-XX:ActiveProcessorCount=2', '-jar', values[name + '-jar'],
            '--server.address=' + bind,
            '--server.port=' + port, ...options], { stdio: ['ignore', log, log], windowsHide: true });
        const exited = once(jvm, 'exit');
        children.push({ jvm, exited });
        // The rejection is consumed by awaitReady; keep it handled during concurrent startup.
        exited.catch(() => {});
        return { name, jvm, exited, port };
    } finally {
        closeSync(log);
    }
}

function awaitReady({ name, jvm, exited, port }) {
    return eventually(name + ' actuator', async () => {
        if (!jvm.pid || jvm.exitCode !== null || jvm.signalCode !== null) {
            const [code, signal] = await exited;
            throw new Error(name + ' exited (' + (code ?? signal) + '). See ' + output);
        }
        const response = await http('http://127.0.0.1:' + port, 'GET', '/actuator/health').catch(() => null);
        return response?.status === 200 && response.body.status === 'UP';
    }, 70_000);
}

const redis = (...args) => docker(['exec', '-T', 'redis', 'redis-cli', '--raw', ...args]);
const sql = (statement, database = 'ticket_availability') => docker(['exec', '-T', 'postgres', 'psql',
    '-XAt', '-v', 'ON_ERROR_STOP=1', '-U', 'postgres', '-d', database, '-c', statement]);
const quote = value => "'" + value.replaceAll("'", "''") + "'";
const admissionKey = id => 'booking:screening:' + id + ':admission';
const pgApprovalPrefix = payment => '/internal/v1/transactions/' + payment + '/approvals/';
const pendingKey = 'booking:checkout-release:pending';
const workKey = entry => 'booking:checkout-release:work:' + entry;
const appliedKey = entry => 'booking:checkout-release:applied:' + entry;
const seen = { booking: new Set(), availability: new Set() };

async function routed(role, method, path, headers, payload) {
    const result = await http(publicUrl, method, path, headers, payload);
    const port = Number(result.upstream?.split(':').at(-1));
    assert.ok(ports[role].includes(port), method + ' ' + path + ' ' + JSON.stringify(result));
    seen[role].add(port);
    return result;
}

async function schedule(totalAllocation) {
    const now = Date.now();
    const screeningId = randomUUID();
    const event = { eventId: randomUUID(), eventType: 'ScreeningScheduled', schemaVersion: 1, screeningId,
        occurredAt: new Date(now).toISOString(), totalAllocation,
        opensAt: new Date(now - 5000).toISOString(), closesAt: new Date(now + 900_000).toISOString(),
        startsAt: new Date(now + 4500_000).toISOString() };
    await docker(['exec', '-T', 'kafka', '/opt/kafka/bin/kafka-console-producer.sh',
        '--bootstrap-server', 'kafka:19092', '--topic', 'screenings.v1', '--property', 'parse.key=true',
        '--property', 'key.separator==', '--sync'], screeningId + '=' + JSON.stringify(event) + '\n');
    await eventually('both projections of ' + screeningId, async () => {
        const [booking, availability] = await Promise.all([
            redis('HGET', admissionKey(screeningId), 'capacity'),
            routed('availability', 'GET', '/api/v1/screenings/' + screeningId)
        ]);
        return booking === '2' && availability.status === 200 && availability.body.ready;
    });
    return screeningId;
}

async function joinQueue(screeningId, buyer = randomUUID()) {
    const headers = { 'X-Buyer-Id': buyer, 'Idempotency-Key': randomUUID() };
    const joined = await routed('booking', 'POST', '/api/v1/screenings/' + screeningId + '/queue-entries', headers);
    assert.equal(joined.status, 201, JSON.stringify(joined));
    const { entry, queueToken } = joined.body;
    const path = '/api/v1/queue-entries/' + entry.entryId;
    assert.equal(joined.location, path);
    assert.equal(entry.status, 'WAITING');
    return { screeningId, buyer, path, entryId: entry.entryId, queueToken };
}

function queueRequest(entry, method, suffix = '', key, payload) {
    return routed('booking', method, entry.path + suffix, { 'X-Buyer-Id': entry.buyer,
        'X-Queue-Token': entry.queueToken, ...(key ? { 'Idempotency-Key': key } : {}) }, payload);
}

function pollInput() {
    return { key: randomUUID(), body: { requestedAt: new Date().toISOString() } };
}

async function poll(entry, request = pollInput()) {
    const result = await queueRequest(entry, 'POST', '/poll', request.key, request.body);
    assert.ok([200, 202].includes(result.status), JSON.stringify(result));
    if (result.status === 202) assert.equal(result.location, entry.path);
    return result;
}

async function admit(entry) {
    return eventually('admission ' + entry.entryId, async () => {
        const request = pollInput();
        const result = await poll(entry, request);
        if (result.body.status !== 'ADMITTED') return null;
        const replay = await poll(entry, request);
        assert.deepEqual(replay.body, result.body);
        const read = await queueRequest(entry, 'GET');
        assert.equal(read.status, 200, JSON.stringify(read));
        assert.equal(read.body.reservationId, result.body.reservationId);
        return { ...entry, reservationId: result.body.reservationId,
            reservationPath: '/api/v1/reservations/' + result.body.reservationId,
            admittedAt: result.body.admittedAt, purchaseDeadline: result.body.purchaseDeadline };
    });
}

function reservation(purchase, method = 'GET', suffix = '', payload, key = randomUUID()) {
    return routed('availability', method, purchase.reservationPath + suffix, { 'X-Buyer-Id': purchase.buyer,
        ...(method === 'GET' ? {} : { 'Idempotency-Key': key }) }, payload);
}

async function select(purchase, quantity) {
    const selected = await reservation(purchase, 'PUT', '/selection', { quantity, expectedSelectionVersion: 0 });
    assert.equal(selected.status, 200, JSON.stringify(selected));
    return selected.body.selectionVersion;
}

function holdSelection(purchase, selectionVersion) {
    return reservation(purchase, 'POST', '/holds', { selectionVersion });
}

async function hold(purchase, quantity) {
    return holdSelection(purchase, await select(purchase, quantity));
}

async function submitPayment(purchase, held) {
    assert.equal(held.status, 201, JSON.stringify(held));
    const { orderId, holdId, amountInWon } = held.body;
    const auth = await http(url('fake-pg'), 'POST', '/mock/v1/authentications',
        { 'X-Buyer-Id': purchase.buyer, 'Idempotency-Key': randomUUID() }, { orderId, amountInWon });
    assert.equal(auth.status, 201, JSON.stringify(auth));
    const { pgPaymentKey } = auth.body;
    const key = randomUUID();
    const first = await reservation(purchase, 'POST', '/payment-attempts', { pgPaymentKey }, key);
    assert.ok([200, 202].includes(first.status), JSON.stringify(first));
    const { attemptId, statusUrl } = first.body;
    assert.ok(attemptId);
    assert.equal(statusUrl, purchase.reservationPath + '/payment-attempts/' + attemptId);
    if (first.status === 202) assert.equal(first.location, statusUrl);
    return { ...purchase, orderId, holdId, pgPaymentKey, attemptId, first };
}

async function awaitIssued(purchase, quantity) {
    const issued = await eventually('issued ' + purchase.reservationId, async () => {
        const current = await reservation(purchase);
        assert.equal(current.status, 200, JSON.stringify(current));
        return current.body.status === 'ISSUED' && current.body;
    });
    assert.equal(issued.issuedQuantity, quantity);
    assert.equal(issued.validQuantity, quantity);
    return { ...purchase, quantity };
}

async function purchaseHeld(purchase, held, quantity) {
    return awaitIssued(await submitPayment(purchase, held), quantity);
}

async function abandon(purchase) {
    const result = await reservation(purchase, 'POST', '/abandonment');
    assert.ok([200, 202, 204].includes(result.status), JSON.stringify(result));
}

async function entrySettlement(entry, outcome) {
    return eventually('checkout release ' + entry.entryId, async () => {
        const entryId = quote(entry.entryId);
        const [raw, score, applied, owner, status, sqlRow] = await Promise.all([
            redis('GET', workKey(entry.entryId)), redis('ZSCORE', pendingKey, entry.entryId),
            redis('GET', appliedKey(entry.entryId)), redis('GET', 'booking:buyer:' + entry.buyer),
            redis('HGET', 'booking:entry:' + entry.entryId, 'status'),
            sql(`SELECT row_to_json(w) FROM checkout_release_work w WHERE entry_id=${entryId}`)
        ]);
        if (!applied || score || !sqlRow || !raw) return null;
        const work = JSON.parse(raw);
        const row = JSON.parse(sqlRow);
        if (!row.registered_at) return null;
        const effect = JSON.parse(applied);
        const { appliedAt, ...released } = effect;
        assert.ok(appliedAt);
        assert.deepEqual(released, work);
        assert.equal(status, 'ENDED');
        assert.equal(owner, '');
        assert.equal(work.entryId, entry.entryId);
        assert.equal(work.reservationId, entry.reservationId);
        assert.equal(work.buyerId, entry.buyer);
        assert.equal(work.screeningId, entry.screeningId);
        assert.equal(work.outcome, outcome);
        assert.equal(work.eventId, row.event_id);
        assert.equal(row.outcome, outcome);
        assert.equal(row.reservation_id, entry.reservationId);
        assert.equal(row.buyer_id, entry.buyer);
        assert.equal(row.screening_id, entry.screeningId);
        return { row, work, effect };
    });
}

async function checkoutCount(screeningId) {
    return Number(await redis('HGET', admissionKey(screeningId), 'checkoutCount'));
}

async function settledStock(screeningId, available, sold, expectedSales) {
    const id = quote(screeningId);
    return eventually('settled stock ' + screeningId, async () => {
        const [stock, json, slots] = await Promise.all([
            redis('HMGET', 'ticket:screening:' + screeningId + ':stock', 'total', 'available', 'held'),
            sql(`SELECT json_build_object('sold', sold_quantity, 'total', total_quantity, 'sales',
                (SELECT coalesce(json_agg(s), '[]') FROM screening_sale s WHERE screening_id=${id}))
                FROM screening_stock WHERE screening_id=${id}`),
            checkoutCount(screeningId)
        ]);
        const [total, free, held] = stock.split(/\r?\n/).map(Number);
        const row = JSON.parse(json);
        if (slots || held || free !== available || row.sold !== sold || row.sales.length !== expectedSales) return null;
        assert.equal(total, row.total);
        assert.equal(total, free + sold);
        assert.equal(row.sales.reduce((net, sale) => net + (sale.restored ? 0 : sale.quantity), 0), sold);
        return { row, redis: { total, free, held, checkoutCount: slots } };
    });
}

async function paymentReceipts(purchase, pg, refundId) {
    const result = await sql(`SELECT json_build_object('id', order_id, 'receipts',
        (SELECT json_agg(r.payload::json) FROM payment_receipt r WHERE r.order_id=o.order_id))
        FROM payment_order o WHERE order_id=${quote(purchase.orderId)}`, 'payments');
    const receipts = JSON.parse(result).receipts;
    assert.equal(receipts.length, refundId ? 2 : 1);
    const approval = receipts.find(receipt => receipt.request.kind === 'APPROVAL');
    assert.equal(approval.status, 'APPROVED');
    assert.equal(approval.request.id, purchase.attemptId);
    const approving = pg.traffic.filter(call => call.method === 'PUT' && call.path.startsWith(pgApprovalPrefix(purchase.pgPaymentKey)));
    assert.equal(approving.length, 1);
    if (refundId) {
        const refund = receipts.find(receipt => receipt.request.kind === 'REFUND');
        assert.equal(refund.status, 'APPROVED');
        assert.equal(refund.request.id, refundId);
        const refundPath = '/internal/v1/transactions/' + purchase.pgPaymentKey + '/refunds/' + refundId;
        assert.equal(pg.traffic.filter(call => call.method === 'PUT' && call.path === refundPath).length, 1);
    }
    return receipts;
}

async function lastSeat(pg) {
    const screeningId = await schedule(10);
    const blocker = await admit(await joinQueue(screeningId));
    const front = await joinQueue(screeningId);
    const behind = await joinQueue(screeningId);
    const [frontPoll, behindPoll] = await Promise.all([poll(front), poll(behind)]);
    const winner = await admit(front);
    assert.equal(behindPoll.body.status, 'WAITING', JSON.stringify(behindPoll));
    assert.equal((await poll(behind)).body.status, 'WAITING');
    assert.equal(await checkoutCount(screeningId), 2);
    const purchase = await purchaseHeld(winner, await hold(winner, 2), 2);
    const release = await entrySettlement(winner, 'SOLD');
    assert.equal(await checkoutCount(screeningId), 1);
    const next = await admit(behind);
    await abandon(blocker);
    await abandon(next);
    const abandoned = await Promise.all([entrySettlement(blocker, 'ABANDONED'), entrySettlement(next, 'ABANDONED')]);
    const withdrawn = await joinQueue(screeningId);
    const deleted = await queueRequest(withdrawn, 'DELETE');
    assert.equal(deleted.status, 200, JSON.stringify(deleted));
    assert.equal(deleted.body.status, 'ENDED');
    const stock = await settledStock(screeningId, 8, 2, 1);
    assert.equal(stock.row.sales[0].hold_id, purchase.holdId);
    assert.equal(stock.row.sales[0].reservation_id, purchase.reservationId);
    evidence.cases.lastSeat = { frontPoll, behindPoll, winner, next, purchase, release, abandoned, deleted, stock,
        receipts: await paymentReceipts(purchase, pg) };
    console.log('PASS final checkout seat: three buyers, FIFO wait, two tickets, one release, following buyer admitted');
}

async function stockContention(pg) {
    const screeningId = await schedule(3);
    const buyers = [await admit(await joinQueue(screeningId)), await admit(await joinQueue(screeningId))];
    assert.equal(await checkoutCount(screeningId), 2);
    const versions = await Promise.all(buyers.map(buyer => select(buyer, 2)));
    const holds = await Promise.all(buyers.map((buyer, index) => holdSelection(buyer, versions[index])));
    const won = holds.findIndex(result => result.status === 201);
    assert.ok(won >= 0, JSON.stringify(holds));
    const lost = 1 - won;
    assert.equal(holds[lost].status, 409, JSON.stringify(holds));
    const partial = await redis('HMGET', 'ticket:screening:' + screeningId + ':stock', 'available', 'held');
    assert.deepEqual(partial.split(/\r?\n/).map(Number), [1, 2]);
    const purchase = await purchaseHeld(buyers[won], holds[won], 2);
    await abandon(buyers[lost]);
    const releases = await Promise.all([entrySettlement(buyers[won], 'SOLD'), entrySettlement(buyers[lost], 'ABANDONED')]);
    evidence.cases.stockContention = { holds, purchase, releases, stock: await settledStock(screeningId, 1, 2, 1),
        receipts: await paymentReceipts(purchase, pg) };
    console.log('PASS parallel all-or-nothing holds: 2+2 requests against 3 tickets, one sale of two');
}

async function refund(pg) {
    const screeningId = await schedule(20);
    const buyer = await admit(await joinQueue(screeningId));
    const purchase = await purchaseHeld(buyer, await hold(buyer, 19), 19);
    const firstRelease = await entrySettlement(purchase, 'SOLD');
    const before = await settledStock(screeningId, 1, 19, 1);
    const key = randomUUID();
    const requested = await reservation(purchase, 'POST', '/cancellation-requests', undefined, key);
    assert.ok([200, 202].includes(requested.status), JSON.stringify(requested));
    const { refundId } = requested.body;
    assert.ok(refundId);
    const path = '/cancellation-requests/' + refundId;
    if (requested.status === 202) assert.equal(requested.location, purchase.reservationPath + path);
    const cancelled = await eventually('refund cancellation ' + refundId, async () => {
        const read = await reservation(purchase, 'GET', path);
        assert.equal(read.status, 200, JSON.stringify(read));
        return read.body.status === 'CANCELLED' && read.body;
    });
    const after = await settledStock(screeningId, 20, 0, 1);
    const checked = await reservation(purchase);
    assert.equal(checked.body.issuedQuantity, 19);
    assert.equal(checked.body.validQuantity, 0);
    const finalRelease = await entrySettlement(purchase, 'SOLD');
    assert.deepEqual(finalRelease, firstRelease);
    assert.equal(after.row.sales[0].hold_id, purchase.holdId);
    assert.equal(after.row.sales[0].quantity, 19);
    assert.equal(after.row.sales[0].restored, true);
    evidence.cases.refund = { purchase, firstRelease, requested, cancelled, checked, before, after,
        receipts: await paymentReceipts(purchase, pg, refundId) };
    console.log('PASS full refund of 19: original issuance retained, zero valid tickets, stock restored, same release record');
}

async function issuanceFailure(pg) {
    const screeningId = await schedule(10);
    const buyer = await admit(await joinQueue(screeningId));
    const held = await hold(buyer, 2);
    assert.equal(await checkoutCount(screeningId), 1);
    await sql(`CREATE FUNCTION block_smoke_issuance() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            IF NEW.reservation_id = ${quote(buyer.reservationId)} AND (NEW.state::json ->> 'issuedQuantity')::int > 0 THEN
                RAISE EXCEPTION 'test: issuance write rejected for %', NEW.reservation_id;
            END IF;
            RETURN NEW;
        END $$;
        CREATE TRIGGER block_smoke_issuance BEFORE UPDATE ON reservation_state
        FOR EACH ROW EXECUTE FUNCTION block_smoke_issuance();`);
    const purchase = await submitPayment(buyer, held);
    assert.equal(purchase.first.status, 202, JSON.stringify(purchase.first));
    const released = await entrySettlement(purchase, 'SOLD');
    const before = await settledStock(screeningId, 8, 2, 1);
    const waiting = await reservation(purchase);
    assert.equal(waiting.status, 200, JSON.stringify(waiting));
    assert.equal(waiting.body.status, 'ISSUANCE_PENDING');
    assert.equal(waiting.body.issuedQuantity, 0);
    assert.equal(waiting.body.validQuantity, 0);
    const failure = 'test: issuance write rejected for ' + purchase.reservationId;
    assert.ok((await docker(['logs', 'postgres'])).includes(failure));
    const originalReceipts = await paymentReceipts(purchase, pg);

    await sql('DROP TRIGGER block_smoke_issuance ON reservation_state; DROP FUNCTION block_smoke_issuance()');
    const recovered = await awaitIssued(purchase, 2);
    const after = await settledStock(screeningId, 8, 2, 1);
    const receipts = await paymentReceipts(purchase, pg);
    assert.deepEqual(receipts, originalReceipts);
    assert.deepEqual(after, before);
    assert.deepEqual(await entrySettlement(purchase, 'SOLD'), released);
    assert.equal(after.row.sales[0].hold_id, purchase.holdId);
    assert.equal(after.row.sales[0].reservation_id, purchase.reservationId);
    evidence.cases.issuanceFailure = { purchase, failure, waiting, released, before, recovered, after, receipts };
    console.log('PASS issuance DB failure: booking slot returned while issue count was zero, original sale issued two on recovery');
}

async function realSmoke() {
    await Promise.all(Object.keys(services).map(name => access(values[name + '-jar'])));
    await docker(['up', '-d', '--wait', '--wait-timeout', '120']);
    await sql('CREATE DATABASE payments');
    const pg = await startApprovalProxy(url('fake-pg'));
    proxies.push(pg);
    evidence.pgTraffic = pg.traffic;
    const database = name => ['--spring.datasource.url=jdbc:postgresql://127.0.0.1:25482/' + name,
        '--spring.datasource.username=postgres', '--spring.datasource.password=stage3-routing-verification'];
    const shared = ['--spring.data.redis.host=127.0.0.1', '--spring.data.redis.port=26429',
        '--spring.kafka.bootstrap-servers=127.0.0.1:' + kafkaPort, '--ticketing.admission.checkout-capacity=2'];
    const jvms = [
        startJvm('fake-pg', []),
        startJvm('payments', [...database('payments'), '--payments.approval.mode=inline', '--payments.pg.base-url=' + pg.url]),
        ...ports.availability.map(port => startJvm('ticket-availability', [...shared, ...database('ticket_availability'),
            '--ticketing.admission.mode=split', '--ticketing.payments.base-url=' + url('payments'),
            '--ticketing.checkout-release.notify-enabled=true'], port, 'availability-' + port)),
        ...ports.booking.map(port => startJvm('booking', [...shared, '--ticket.availability.base-url=' + url('ticket-availability')],
            port, 'booking-' + port))
    ];
    await Promise.all(jvms.map(awaitReady));
    for (const path of ['/internal/v1/screenings/unknown/readiness', '/ops/v1/screenings/unknown', '/actuator/health']) {
        const blocked = await http(publicUrl, 'GET', path);
        assert.equal(blocked.status, 404);
        assert.equal(blocked.upstream, null);
    }
    assert.equal((await http(url('ticket-availability'), 'GET', '/actuator/health')).status, 200);
    await lastSeat(pg);
    await stockContention(pg);
    await refund(pg);
    await issuanceFailure(pg);
    evidence.upstreams = Object.fromEntries(Object.entries(seen).map(([role, values]) => [role, [...values].sort()]));
    assert.deepEqual(evidence.upstreams, ports);
    assert.equal(await redis('ZCARD', pendingKey), '0');
}

async function installNginxConfig() {
    assert.ok(!values.baseline || values['routes-only'], '--baseline is only for the route regression');
    const conf = values.baseline ? 'default.conf' : 'stage3.conf';
    let content = await readFile(join(root, 'load-test', 'nginx', conf), 'utf8');
    for (const [from, to] of [[18181, 28481], [18182, 28482], [18185, 28485], [18186, 28486]]) {
        content = content.replaceAll(':' + from, ':' + to);
    }
    await writeFile(join(output, 'nginx.conf'), content);
}

async function routeContract() {
    const servers = [];
    try {
        for (const [role, targets] of Object.entries(ports)) {
            for (const port of targets) {
                const server = createServer(async (request, response) => {
                    const chunks = [];
                    for await (const chunk of request) chunks.push(chunk);
                    response.writeHead(200, { 'Content-Type': 'application/json', Location: '/same-location' })
                        .end(JSON.stringify({ role, port, method: request.method, path: request.url,
                            buyer: request.headers['x-buyer-id'], queueToken: request.headers['x-queue-token'],
                            key: request.headers['idempotency-key'], raw: Buffer.concat(chunks).toString('utf8') }));
                });
                server.listen(port, '0.0.0.0');
                servers.push(server);
                await once(server, 'listening');
            }
        }
        await docker(['up', '-d', 'nginx']);
        const cases = [
            ['POST', '/api/v1/screenings/test/queue-entries', 'booking'],
            ['GET', '/api/v1/queue-entries/test', 'booking'],
            ['POST', '/api/v1/queue-entries/test/poll?probe=1', 'booking'],
            ['DELETE', '/api/v1/queue-entries/test', 'booking'],
            ['GET', '/api/v1/screenings/test', 'availability'],
            ['POST', '/api/v1/reservations/test/payment-attempts', 'availability'],
            ['GET', '/api/v1/reservations/test/cancellation-requests/test', 'availability']
        ];
        await eventually('Nginx socket', () => http(publicUrl, 'GET', '/api/v1/screenings/test').catch(() => null));
        evidence.cases.routes = [];
        for (const [method, path, role] of cases) {
            const headers = { 'X-Buyer-Id': 'buyer', 'X-Queue-Token': 'token', 'Idempotency-Key': 'key' };
            const payload = method === 'POST' ? { probe: true } : undefined;
            const result = await http(publicUrl, method, path, headers, payload);
            evidence.cases.routes.push({ method, path, role, result });
            assert.equal(result.status, 200);
            assert.equal(result.body.role, role, method + ' ' + path + ' reached the wrong upstream');
            assert.ok(ports[role].includes(result.body.port));
            assert.ok(result.upstream.endsWith(':' + result.body.port));
            assert.deepEqual(result.body, { role, port: result.body.port, method, path, buyer: 'buyer',
                queueToken: 'token', key: 'key', raw: payload ? JSON.stringify(payload) : '' });
            assert.equal(result.location, '/same-location');
        }
        for (const path of ['/internal/v1/screenings/test/readiness', '/ops/v1/screenings/test', '/actuator/health',
            '/mock/v1/authentications', '/api/v1/screenings/test/queue-entries/unknown']) {
            const result = await http(publicUrl, 'GET', path);
            assert.equal(result.status, 404, path);
            assert.equal(result.upstream, null, path);
        }
        console.log('PASS route contract: allowed paths, denied paths, request headers and Location');
    } finally {
        for (const server of servers) {
            server.close();
            server.closeAllConnections();
        }
    }
}

console.log('Evidence: ' + output + '\nCompose project: ' + project);
try {
    await installNginxConfig();
    if (values['routes-only']) await routeContract();
    else await realSmoke();
} catch (error) {
    evidence.failure = error.stack;
    throw error;
} finally {
    for (const proxy of proxies) proxy.close();
    await Promise.all(children.filter(({ jvm }) => jvm.pid && jvm.exitCode === null && jvm.signalCode === null)
        .map(({ jvm, exited }) => { jvm.kill(); return exited; }));
    try {
        await docker(['down', '--volumes']);
    } catch (error) {
        evidence.cleanupFailure = error.stack;
        console.error('Cleanup of ' + project + ' failed', error);
        process.exitCode = 1;
    } finally {
        await writeFile(join(output, 'evidence.json'), JSON.stringify(evidence, null, 2) + '\n');
    }
}
