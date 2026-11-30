import assert from 'node:assert/strict';
import { execFile, spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { closeSync, openSync } from 'node:fs';
import { access, mkdtemp, readFile, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';
import { createInterface } from 'node:readline';
import { startRedisReplyProxy } from '../../../ticket-availability/verification/checkout-release/redis-reply-proxy.mjs';

const { values } = parseArgs({ options: {
    java: { type: 'string', default: 'java' },
    jar: { type: 'string', default: fileURLToPath(new URL('../../build/libs/booking-0.0.1-SNAPSHOT.jar', import.meta.url)) },
    'poll-only': { type: 'boolean', default: false }
} });
const compose = fileURLToPath(new URL('./compose.yaml', import.meta.url));
const project = 'checkout-return-verify-' + randomUUID().slice(0, 8);
const output = await mkdtemp(join(tmpdir(), 'checkout-return-verification-'));
const topic = 'checkout.release-ready.v1';
const group = 'booking.checkout-release-ready.v1';
const listener = 'com.example.ticketing.booking.admission.infrastructure.CheckoutReleaseListener';
const pendingKey = 'booking:checkout-release:pending';
const workKey = id => 'booking:checkout-release:work:' + id;
const appliedKey = id => 'booking:checkout-release:applied:' + id;
const admissionKey = id => 'booking:screening:' + id + ':admission';
const entryKey = id => 'booking:entry:' + id;
const ownerKey = id => 'booking:buyer:' + id;
const audit = { project, cases: {} };
const children = [];

function docker(args, input) {
    return new Promise((resolve, reject) => {
        const child = execFile('docker', ['compose', '-p', project, '-f', compose, ...args],
            { timeout: 120_000 }, (error, out, err) => {
                if (error) reject(new Error(args.join(' ') + '\n' + err, { cause: error }));
                else resolve(out.trimEnd());
            });
        child.stdin.on('error', () => {});
        child.stdin.end(input);
    });
}

const redis = (...args) => docker(['exec', '-T', 'redis', 'redis-cli', '--raw', ...args]);

async function eventually(label, operation, timeout = 20_000) {
    const end = Date.now() + timeout;
    do {
        const value = await operation();
        if (value) return value;
        await delay(100);
    } while (Date.now() < end);
    throw new Error('Timed out waiting for ' + label);
}

function startBooking(name, port, filter, { debug = false, redisPort = 26419 } = {}) {
    const log = openSync(join(output, name + '.log'), 'w');
    try {
        const jvm = spawn(values.java, [
            ...(debug ? ['-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:0'] : []),
            '-jar', values.jar, '--server.address=127.0.0.1', '--server.port=' + port,
            '--spring.data.redis.port=' + redisPort, '--spring.kafka.bootstrap-servers=127.0.0.1:29096',
            '--spring.kafka.consumer.properties.session.timeout.ms=6000',
            '--spring.kafka.consumer.properties.heartbeat.interval.ms=1000', ...filter
        ], { stdio: ['ignore', log, log], windowsHide: true });
        const exited = once(jvm, 'exit');
        exited.catch(() => {});
        children.push({ jvm, exited });
        return { jvm, exited, port, name };
    } finally {
        closeSync(log);
    }
}

async function waitReady(node) {
    await eventually('booking health at ' + node.port, async () => {
        if (!node.jvm.pid || node.jvm.exitCode !== null) {
            throw new Error('JVM exited: ' + node.name);
        }
        try {
            const result = await fetch('http://127.0.0.1:' + node.port + '/actuator/health',
                { signal: AbortSignal.timeout(1000) });
            return result.status === 200;
        } catch {
            return false;
        }
    }, 60_000);
}

function entry(buyerId = randomUUID()) {
    return { entryId: randomUUID(), screeningId: randomUUID(), buyerId, reservationId: randomUUID(),
        orderId: randomUUID(), token: randomUUID(), eventId: randomUUID() };
}

async function seed(owner, count = 1, registered = true) {
    const now = Date.now();
    const expiresAt = now + 30_000;
    const { entryId, screeningId, buyerId, reservationId, orderId, token, eventId } = owner;
    await redis('HSET', admissionKey(screeningId), 'capacity', String(count), 'checkoutCount', String(count),
        'opensAt', String(now - 60_000), 'closesAt', String(now + 600_000), 'waitingLimit', '100',
        'lastIssuedNumber', '1');
    await redis('HSET', entryKey(entryId), 'status', 'ADMITTED', 'entryId', entryId, 'screeningId', screeningId,
        'buyerId', buyerId, 'token', token, 'queueNumber', '1', 'reservationId', reservationId,
        'admittedAt', String(now), 'purchaseDeadline', String(now + 300_000), 'expiresAt', String(expiresAt));
    await redis('SET', ownerKey(buyerId), entryId);
    const event = { eventId, eventType: 'CheckoutReleaseReady', schemaVersion: 1, entryId, screeningId,
        buyerId, reservationId, orderId, outcome: 'SOLD', occurredAt: new Date(now).toISOString() };
    if (registered) {
        await redis('SET', workKey(entryId), JSON.stringify(event));
        await redis('ZADD', pendingKey, String(now), entryId);
    }
    return event;
}

async function state(current) {
    const { entryId, screeningId, buyerId } = current;
    const [status, reason, count, owner, pending, applied, work] = await Promise.all([
        redis('HGET', entryKey(entryId), 'status'),
        redis('HGET', entryKey(entryId), 'reason'),
        redis('HGET', admissionKey(screeningId), 'checkoutCount'),
        redis('GET', ownerKey(buyerId)),
        redis('ZSCORE', pendingKey, entryId),
        redis('GET', appliedKey(entryId)),
        redis('GET', workKey(entryId))
    ]);
    return { status, reason, count: Number(count), owner, pending, applied: applied ? JSON.parse(applied) : null,
        work: work ? JSON.parse(work) : null };
}

async function assertView(node, current, status) {
    const response = await fetch('http://127.0.0.1:' + node.port + '/api/v1/queue-entries/' + current.entryId,
        { headers: { 'X-Buyer-Id': current.buyerId, 'X-Queue-Token': current.token }, signal: AbortSignal.timeout(4000) });
    assert.equal(response.status, 200);
    const body = await response.json();
    assert.equal(body.status, status);
    return body;
}

async function pollWithoutNotice() {
    const node = startBooking('booking-poll', 28495, ['--booking.checkout-release.kafka.enabled=false',
        '--booking.checkout-release.poll-delay-ms=1000']);
    await waitReady(node);
    const original = entry();
    const work = await seed(original);
    try {
        await eventually('Redis poll without Kafka notice', async () =>
            await redis('HGET', entryKey(original.entryId), 'status') === 'ENDED', 6000);
    } finally {
        audit.cases.pollWithoutNotice = await state(original);
    }
    const final = audit.cases.pollWithoutNotice;
    assert.equal(final.reason, 'PURCHASE_ENDED');
    assert.equal(final.count, 0);
    assert.equal(final.owner, '');
    assert.equal(final.pending, '');
    assert.equal(final.applied?.eventId, work.eventId);
    assert.deepEqual(final.work, work);
    assert.equal((await assertView(node, original, 'ENDED')).reason, 'PURCHASE_ENDED');
    node.jvm.kill();
    await node.exited;
}

const kafka = (script, args, input) => docker(['exec', '-T', 'kafka', '/opt/kafka/bin/' + script + '.sh',
    '--bootstrap-server', 'kafka:19092', ...args], input);

async function publish(key, event) {
    await kafka('kafka-console-producer',
        ['--topic', topic, '--property', 'parse.key=true', '--property', 'key.separator=|'],
        key + '|' + JSON.stringify(event) + '\n');
}

async function committedOffset() {
    const status = await kafka('kafka-consumer-groups', ['--describe', '--group', group]);
    const fields = status.split(/\r?\n/).map(line => line.trim().split(/\s+/))
        .find(parts => parts[0] === group && parts[1] === topic && parts[2] === '0');
    return fields?.[3] === undefined || fields[3] === '-' ? null : Number(fields[3]);
}

async function gateBeforeAck(node) {
    const log = join(output, node.name + '.log');
    const port = await eventually('JDWP port', async () =>
        (await readFile(log, 'utf8')).match(/Listening for transport dt_socket at address: (\d+)/)?.[1]);
    const source = fileURLToPath(new URL('../../src/main/java/' + listener.replaceAll('.', '/') + '.java',
        import.meta.url));
    const ackLine = (await readFile(source, 'utf8')).split(/\r?\n/).findIndex(line => line.includes('.acknowledge()')) + 1;
    assert.ok(ackLine > 0);
    const helper = spawn(values.java, ['--add-modules', 'jdk.jdi',
        fileURLToPath(new URL('./AckGate.java', import.meta.url)), port, listener, String(ackLine)],
    { stdio: ['ignore', 'pipe', 'inherit'], windowsHide: true });
    const exited = once(helper, 'exit');
    exited.catch(() => {});
    children.push({ jvm: helper, exited });
    const markers = new Set();
    createInterface({ input: helper.stdout }).on('line', line => markers.add(line));
    function wait(marker) {
        return eventually('JDI ' + marker, () => {
            assert.equal(helper.exitCode, null, 'JDI helper exited before ' + marker);
            return markers.has(marker);
        });
    }
    await wait('READY');
    return () => wait('BEFORE_ACK');
}

async function kafkaReplayAfterKill(redisProxy) {
    await kafka('kafka-topics', ['--create', '--if-not-exists', '--topic', topic,
        '--partitions', '1', '--replication-factor', '1']);
    const listen = ['--booking.checkout-release.poll-delay-ms=600000'];
    const original = entry();
    const node = startBooking('booking-before-ack', 28495, listen, { debug: true });
    await waitReady(node);
    const awaitBeforeAck = await gateBeforeAck(node);
    const work = await seed(original);
    assert.equal((await state(original)).status, 'ADMITTED');
    await publish(original.entryId, work);
    await awaitBeforeAck();
    const before = await state(original);
    assert.equal(before.status, 'ENDED');
    assert.equal(before.reason, 'PURCHASE_ENDED');
    assert.equal(before.count, 0);
    assert.equal(before.owner, '');
    assert.equal(before.pending, '');
    assert.equal(before.applied?.eventId, work.eventId);
    const offsetBeforeKill = await committedOffset();
    assert.ok(offsetBeforeKill === null || offsetBeforeKill === 0);
    assert.equal(node.jvm.kill('SIGKILL'), true);
    const [, signal] = await node.exited;
    assert.equal(signal, 'SIGKILL');

    const later = entry(original.buyerId);
    await seed(later, 1, false);
    const laterBefore = await state(later);
    const restarted = startBooking('booking-after-ack-loss', 28495, listen, { redisPort: redisProxy.port });
    await waitReady(restarted);
    assert.notEqual(restarted.jvm.pid, node.jvm.pid);
    await eventually('Kafka replay offset after restart', async () => await committedOffset() === 1, 40_000);
    // A duplicate with a new eventId, then a malformed identity and an inconsistent Kafka key.
    await publish(original.entryId, { ...work, eventId: randomUUID() });
    await publish(original.entryId, { ...work, buyerId: randomUUID() });
    await publish(later.entryId, work);
    await eventually('Kafka offset after duplicates and invalid notices', async () => await committedOffset() === 4);
    const after = await state(original);
    const laterAfter = await state(later);
    assert.deepEqual(after.applied, before.applied);
    assert.deepEqual(after.work, work);
    assert.equal(after.count, 0);
    assert.equal(after.owner, later.entryId);
    assert.deepEqual(laterAfter, laterBefore);
    await assertView(restarted, original, 'ENDED');
    await assertView(restarted, later, 'ADMITTED');
    audit.cases.kafkaReplayAfterKill = { signal, offsetBeforeKill, finalOffset: await committedOffset(), oldPid: node.jvm.pid,
        newPid: restarted.jvm.pid, before, after, laterBefore, laterAfter };
    console.log('PASS Redis effect survives Kafka ACK loss and replay leaves the newer entry intact');
}

async function redisApplyResponseLoss(redisProxy) {
    const original = entry();
    const work = await seed(original);
    const before = await state(original);
    assert.equal(before.count, 1);
    assert.equal(before.applied, null);
    const fault = redisProxy.dropReplyForKey(workKey(original.entryId));
    await publish(original.entryId, work);
    const dropped = await eventually('Redis RELEASED response dropped', () => fault.calls.find(call => call.responseLost));
    assert.match(dropped.response, /\r\nRELEASED$/);
    await eventually('Redis ALREADY_RELEASED on retry', () =>
        fault.calls.some(call => /\r\nALREADY_RELEASED$/.test(call.response)));
    await eventually('Kafka ACK after Redis retry', async () => await committedOffset() === 5);
    const after = await state(original);
    assert.equal(after.status, 'ENDED');
    assert.equal(after.count, 0);
    assert.equal(after.owner, '');
    assert.equal(after.pending, '');
    assert.deepEqual(after.work, work);
    const { appliedAt, ...recorded } = after.applied;
    assert.ok(Number.isFinite(Date.parse(appliedAt)));
    assert.deepEqual(recorded, work);
    audit.cases.redisApplyResponseLoss = { before, after, calls: fault.calls, committedOffset: await committedOffset() };
    console.log('PASS dropped Redis apply response retries to the original release and one Kafka ACK');
}

console.log('Evidence: ' + output);
let redisProxy;
try {
    await access(values.jar);
    await docker(['up', '-d', '--wait']);
    await pollWithoutNotice();
    console.log('PASS poll returns an original slot with no Kafka notice');
    if (!values['poll-only']) {
        redisProxy = await startRedisReplyProxy(26419);
        await kafkaReplayAfterKill(redisProxy);
        await redisApplyResponseLoss(redisProxy);
    }
} catch (error) {
    audit.failure = error.stack;
    throw error;
} finally {
    await Promise.all(children.filter(({ jvm }) => jvm.pid && jvm.exitCode === null && jvm.signalCode === null)
        .map(({ jvm, exited }) => { jvm.kill(); return exited; }));
    redisProxy?.close();
    try {
        await docker(['down', '--volumes', '--remove-orphans']);
    } catch (error) {
        audit.cleanupFailure = error.stack;
        process.exitCode = 1;
    } finally {
        await writeFile(join(output, 'evidence.json'), JSON.stringify(audit, null, 2) + '\n');
    }
}
