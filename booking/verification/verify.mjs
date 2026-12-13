import assert from 'node:assert/strict';
import { execFile, spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { closeSync, openSync } from 'node:fs';
import { access, mkdtemp, readFile, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { createInterface } from 'node:readline';
import { parseArgs, promisify } from 'node:util';
import { setTimeout as delay } from 'node:timers/promises';
import { startFaultProxy, startPrepareGate } from './fault-proxy.mjs';

const root = fileURLToPath(new URL('../../', import.meta.url));
const { values } = parseArgs({ options: {
    'booking-jar': { type: 'string', default: join(root, 'booking/build/libs/booking-0.0.1-SNAPSHOT.jar') },
    'availability-jar': { type: 'string', default: join(root, 'ticket-availability/build/libs/ticket-availability-0.0.1-SNAPSHOT.jar') },
    'restart-only': { type: 'boolean', default: false },
    'adaptive-poll-only': { type: 'boolean', default: false },
    'http-contract-only': { type: 'boolean', default: false },
    java: { type: 'string', default: 'java' }
} });
const modes = ['restart-only', 'adaptive-poll-only', 'http-contract-only'];
assert.ok(modes.filter(mode => values[mode]).length <= 1, 'Select one verification mode');
const ownedStartup = values['adaptive-poll-only'] || values['http-contract-only'];
let java = values.java;
if (ownedStartup && process.platform === 'win32') {
    // Windows java on PATH may be a launcher that leaves the JVM alive when killed.
    const { stderr } = await promisify(execFile)(java, ['-XshowSettings:properties', '-version'],
        { timeout: 15_000, windowsHide: true });
    const javaHome = stderr.match(/^\s*java\.home\s*=\s*(.+)$/m)?.[1].trim();
    assert.ok(javaHome, `Cannot locate the JVM executable from ${java}`);
    java = join(javaHome, 'bin', 'java.exe');
    await access(java);
}
const project = `booking-verify-${randomUUID().slice(0, 8)}`;
const composeFile = fileURLToPath(new URL('./compose.yaml', import.meta.url));
const ports = values['adaptive-poll-only']
    ? { availability: 28381, bookingA: 28382, bookingB: 28383, postgres: 25454, redis: 26399, kafka: 29093 }
    : { availability: 28181, bookingA: 28182, bookingB: 28183, postgres: 25432, redis: 26379, kafka: 29092 };
const availability = `http://127.0.0.1:${ports.availability}`;
const bookingA = `http://127.0.0.1:${ports.bookingA}`;
const bookingB = `http://127.0.0.1:${ports.bookingB}`;
const composeEnvironment = { ...process.env, VERIFY_POSTGRES_PORT: String(ports.postgres),
    VERIFY_REDIS_PORT: String(ports.redis), VERIFY_KAFKA_PORT: String(ports.kafka) };
const children = [];
const proxies = [];
const evidence = { project, java, endpoints: { availability, bookingA, bookingB }, processes: {}, cases: {}, polls: [] };

function docker(args, input) {
    return new Promise((resolve, reject) => {
        const child = execFile('docker', ['compose', '-f', composeFile, '-p', project, ...args],
            { timeout: 180_000, env: composeEnvironment }, (error, stdout, stderr) => {
                if (error) reject(new Error(`${args.join(' ')} failed\n${stdout}${stderr}`, { cause: error }));
                else resolve(stdout.trim());
            });
        child.stdin.on('error', () => {});
        child.stdin.end(input);
    });
}

async function http(base, method, path, headers, payload) {
    const { status, body } = await wireHttp(base, method, path, headers, payload);
    return { status, body };
}

async function wireHttp(base, method, path, headers, payload, { diagnostic = false } = {}) {
    const body = typeof payload === 'string' ? payload : JSON.stringify(payload);
    const response = await fetch(base + path, {
        method, headers: body === undefined ? headers : { 'Content-Type': 'application/json', ...headers },
        body, redirect: 'manual', signal: AbortSignal.timeout(5000)
    });
    const raw = await response.text();
    const contentType = response.headers.get('content-type');
    if (diagnostic) {
        let parsed = raw || null;
        if (raw) {
            try { parsed = JSON.parse(raw); } catch { /* Keep the raw body if the fallback did not return JSON. */ }
        }
        return { status: response.status, headers: {
            allow: response.headers.get('allow'), accept: response.headers.get('accept'), 'content-type': contentType
        }, body: parsed };
    }
    return { status: response.status, body: raw ? JSON.parse(raw) : null,
        contentType, location: response.headers.get('location') };
}

async function eventually(label, operation, timeout = 10_000, signal) {
    const deadline = Date.now() + timeout;
    let lastError;
    do {
        try {
            const value = await operation();
            if (value) return value;
        } catch (error) {
            lastError = error;
        }
        await delay(80, undefined, { signal });
    } while (Date.now() < deadline);
    throw new Error(`Timed out waiting for ${label}`, { cause: lastError });
}

function startJvm(name, jar, port, options, output, redisPort = ports.redis) {
    const log = openSync(join(output, `${name}.log`), 'w');
    try {
        const debug = name === 'availability' || modes.some(mode => values[mode]) ? []
            : ['-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:0'];
        const child = spawn(java, [...debug, '-jar', resolve(jar), `--server.port=${port}`,
            '--spring.data.redis.host=127.0.0.1', `--spring.data.redis.port=${redisPort}`,
            `--spring.kafka.bootstrap-servers=127.0.0.1:${ports.kafka}`,
            ...(ownedStartup ? ['--server.address=127.0.0.1'] : []),
            '--ticketing.admission.checkout-capacity=1', ...options],
        { stdio: ['ignore', log, log], windowsHide: true });
        child.on('error', error => { evidence.processes[name].error = String(error); });
        children.push(child);
        evidence.processes[name] = { pid: child.pid, port };
        return child;
    } finally {
        closeSync(log);
    }
}

async function newProxy() {
    const proxy = await startFaultProxy(availability);
    proxies.push(proxy);
    return proxy;
}

function startBookingJvm(name, port, proxy, output, redisPort) {
    return startJvm(name, values['booking-jar'], port, [`--ticket.availability.base-url=${proxy.url}`,
        '--ticket.availability.connect-timeout=250ms', '--ticket.availability.read-timeout=500ms',
        ...(values['adaptive-poll-only'] ? ['--ticketing.admission.adaptive-poll-hint-enabled=true'] : []),
        '--ticket.admission.recovery-delay-ms=250'], output, redisPort);
}

async function waitForJvm(child, base, output) {
    const startup = new AbortController();
    const ready = eventually(`${base} actuator`, async () => {
        if (ownedStartup) {
            const [name, owner] = Object.entries(evidence.processes).find(([, owner]) => owner.pid === child.pid);
            const application = name === 'availability' ? 'TicketAvailabilityApplication' : 'BookingApplication';
            const log = await readFile(join(output, `${name}.log`), 'utf8');
            if (!log.split('\n').some(line =>
                line.includes(` ${owner.pid} --- `) && line.includes(`Started ${application} in `))) return false;
        }
        const response = await http(base, 'GET', '/actuator/health');
        return response.status === 200 && response.body.status === 'UP';
    }, 90_000, startup.signal);
    const failure = once(child, 'exit').then(([code, signal]) => {
        throw new Error(`JVM ${child.pid} exited (${code ?? signal}). See logs in ${output}`);
    });
    try {
        await Promise.race([ready, failure]);
    } finally {
        startup.abort();
    }
}

async function attachWindowGate(name, output) {
    const port = await eventually(`${name} JVM debug port`, async () =>
        (await readFile(join(output, `${name}.log`), 'utf8')).match(/Listening for transport dt_socket at address: (\d+)/)?.[1]);
    const source = fileURLToPath(new URL('./WindowGate.java', import.meta.url));
    const helper = spawn(values.java, ['--add-modules', 'jdk.jdi', source, port],
        { stdio: ['pipe', 'pipe', 'inherit'], windowsHide: true });
    children.push(helper);
    helper.stdin.on('error', () => {});
    const events = [];
    const lines = createInterface({ input: helper.stdout });
    lines.on('line', line => events.push(line));
    await eventually(`${name} debugger ready`, () => events.includes('READY'));
    return {
        events,
        seen: () => eventually(`${name} dispatches its batch`, () => events.find(line => line.startsWith('BATCH ')), 4000),
        release: () => helper.stdin.write('RELEASE\n'),
        close: () => helper.stdin.write('STOP\n')
    };
}

const redis = (...args) => docker(['exec', '-T', 'redis', 'redis-cli', '--raw', ...args]);
const sql = statement => docker(['exec', '-T', 'postgres', 'psql', '-XAt', '-v', 'ON_ERROR_STOP=1',
    '-U', 'postgres', '-d', 'ticket_availability', '-c', statement]);
const quote = value => `'${value.replaceAll("'", "''")}'`;
const admissionKey = id => `booking:screening:${id}:admission`;
const waitingKey = id => `booking:screening:${id}:waiting`;
const stockKey = id => `ticket:screening:${id}:stock`;
const readinessKey = id => `ticket:screening:${id}:booking-ready`;
const checkoutCount = id => redis('HGET', admissionKey(id), 'checkoutCount');
const entryStatus = id => redis('HGET', `booking:entry:${id}`, 'status');
const readiness = id => `/internal/v1/screenings/${id}/readiness`;
const preparation = id => `/internal/v1/admission-preparations/${id}`;

async function rankLookups() {
    const commandStats = await redis('INFO', 'commandstats');
    return Number(commandStats.match(/^cmdstat_zrank:calls=(\d+),/m)?.[1] ?? 0);
}

async function publish(...events) {
    await docker(['exec', '-T', 'kafka', '/opt/kafka/bin/kafka-console-producer.sh',
        '--bootstrap-server', 'kafka:19092', '--topic', 'screenings.v1', '--property', 'parse.key=true',
        '--property', 'key.separator==', '--sync'], events.map(event => `${event.screeningId}=${JSON.stringify(event)}\n`).join(''));
}

function schedule(closeInMs = 900_000) {
    const now = Date.now();
    return { eventId: randomUUID(), eventType: 'ScreeningScheduled', schemaVersion: 1,
        occurredAt: new Date(now).toISOString(), screeningId: randomUUID(), totalAllocation: 10,
        opensAt: new Date(now - 5000).toISOString(), closesAt: new Date(now + closeInMs).toISOString(),
        startsAt: new Date(now + closeInMs + 3600_000).toISOString() };
}

async function waitForScreening(event) {
    const id = event.screeningId;
    await eventually(`both projections of ${id}`, async () => {
        const [capacity, total] = await Promise.all([
            redis('HGET', admissionKey(id), 'capacity'), redis('GET', readinessKey(id))
        ]);
        return capacity === '1' && total === String(event.totalAllocation);
    }, 20_000);
}

async function enqueue(base, screeningId) {
    const buyer = randomUUID();
    const response = await http(base, 'POST', `/api/v1/screenings/${screeningId}/queue-entries`,
        { 'X-Buyer-Id': buyer, 'Idempotency-Key': `join-${buyer}` });
    assert.equal(response.status, 201, JSON.stringify(response));
    const { entry, queueToken } = response.body;
    assert.equal(entry.status, 'WAITING');
    return { id: entry.entryId, buyer, headers: { 'X-Buyer-Id': buyer, 'X-Queue-Token': queueToken },
        path: `/api/v1/queue-entries/${entry.entryId}` };
}

function newPoll(entry) {
    return { headers: { ...entry.headers, 'Idempotency-Key': randomUUID() }, payload: { requestedAt: new Date().toISOString() } };
}

async function poll(base, entry, request = newPoll(entry)) {
    const result = await http(base, 'POST', `${entry.path}/poll`, request.headers, request.payload);
    evidence.polls.push({ base, entryId: entry.id, key: request.headers['Idempotency-Key'], result });
    return result;
}

async function database(entryId) {
    const record = await sql(`SELECT json_build_object(
        'preparation', (SELECT row_to_json(p) FROM admission_preparation p WHERE p.entry_id=${quote(entryId)}),
        'reservation', (SELECT json_build_object('id', reservation_id, 'deadline', deadline)
            FROM reservation_state WHERE entry_id=${quote(entryId)}))`);
    return JSON.parse(record);
}

function lost(proxy, method, path) {
    return eventually(`${method} ${path} response loss`, () => proxy.traffic.find(record =>
        record.method === method && record.path === path && record.responseLost));
}

function assertNoAdmission(view) {
    assert.equal(view?.reservationId ?? null, null);
    assert.equal(view?.admittedAt ?? null, null);
    assert.equal(view?.purchaseDeadline ?? null, null);
}

function assertSameAdmission(actual, expected) {
    assert.equal(actual.status, 'ADMITTED');
    for (const field of ['reservationId', 'admittedAt', 'purchaseDeadline']) {
        assert.ok(expected[field], `Missing ${field}`);
        assert.equal(actual[field], expected[field], field);
    }
}

function observeCheckoutReturn(occupied, candidate, screeningId, samples) {
    const script = `
        local clock = redis.call('TIME')
        local receipt = redis.call('EXISTS', KEYS[1]) == 1
        local entry = redis.call('HMGET', KEYS[2], 'status', 'expiresAt')
        return cjson.encode({
            at = tonumber(clock[1]) * 1000 + tonumber(clock[2]) / 1000,
            receipt = receipt, status = entry[1], expiresAt = tonumber(entry[2]),
            count = tonumber(redis.call('HGET', KEYS[3], 'checkoutCount')),
            head = redis.call('ZRANGE', KEYS[4], 0, 0)[1]
        })
    `;
    const child = spawn('docker', ['compose', '-f', composeFile, '-p', project,
        'exec', '-T', 'redis', 'redis-cli', '--raw', '-r', '320', '-i', '0.05',
        'EVAL_RO', script, '4', `booking:checkout-release:applied:${occupied.id}`,
        `booking:entry:${candidate.id}`, admissionKey(screeningId), waitingKey(screeningId)],
    { stdio: ['ignore', 'pipe', 'inherit'], env: composeEnvironment, windowsHide: true });
    children.push(child);
    const lines = createInterface({ input: child.stdout });
    let failure;
    child.on('error', error => { failure = error; });
    lines.on('line', line => {
        try { samples.push(JSON.parse(line)); }
        catch (error) { failure = new Error(`Redis observation failed: ${line}`, { cause: error }); }
    });
    return (label, predicate) => eventually(label, () => {
        if (failure) throw failure;
        return samples.find(predicate);
    });
}

async function adaptivePollAfterWithdrawals() {
    const event = schedule();
    const screeningId = event.screeningId;
    const trace = { event, withdrawals: [], samples: [] };
    evidence.cases.adaptivePollAfterWithdrawals = trace;
    await publish(event);
    await waitForScreening(event);
    const occupied = await enqueue(bookingA, screeningId);
    const initialAdmission = await poll(bookingA, occupied);
    assert.equal(initialAdmission.status, 200);
    assert.equal(initialAdmission.body.status, 'ADMITTED');
    assert.equal(await checkoutCount(screeningId), '1');

    const predecessors = [];
    for (let batch = 0; batch < 5; batch++) {
        predecessors.push(...await Promise.all(Array.from({ length: 20 }, () => enqueue(bookingA, screeningId))));
    }
    const candidate = await enqueue(bookingA, screeningId);
    const trailing = await enqueue(bookingB, screeningId);
    trace.entries = { occupied: occupied.id, candidate: candidate.id, trailing: trailing.id };
    const request = newPoll(candidate);
    const sentAt = performance.now();
    const initial = await poll(bookingA, candidate, request);
    assert.equal(initial.status, 200);
    assert.equal(initial.body.status, 'WAITING');
    assert.equal(initial.body.position, 101);
    const hint = initial.body.nextPollAfterMs;
    assert.ok(Number.isInteger(hint) && hint >= 4000 && hint <= 6000 && hint % 100 === 0,
        `Expected a 4000–6000 ms hint in 100 ms steps at position 101, got ${hint}`);
    assert.equal(Date.parse(initial.body.queueExpiresAt) - Date.parse(initial.body.lastRenewedAt), 30_000);
    assert.deepEqual(await poll(bookingB, candidate, request), initial);
    trace.hint = hint;

    const nextPollAt = sentAt + hint;
    for (let offset = 0; offset < predecessors.length; offset += 20) {
        await Promise.all(predecessors.slice(offset, offset + 20).map(async entry => {
            const response = await http(bookingA, 'DELETE', entry.path, entry.headers);
            assert.equal(response.status, 200);
            assert.equal(response.body.status, 'ENDED');
            assert.equal(response.body.reason, 'WITHDRAWN');
            trace.withdrawals.push(entry.id);
        }));
    }
    assert.equal(new Set(trace.withdrawals).size, 100);

    const observe = observeCheckoutReturn(occupied, candidate, screeningId, trace.samples);
    const before = await observe('FIFO lead with full checkout', sample => !sample.receipt);
    assert.equal(before.head, candidate.id);
    assert.equal(before.status, 'WAITING');
    assert.equal(before.count, 1);
    assert.equal(before.expiresAt, Date.parse(initial.body.queueExpiresAt));
    assert.ok(before.at < before.expiresAt);

    trace.abandonment = await http(availability, 'POST',
        `/api/v1/reservations/${initialAdmission.body.reservationId}/abandonment`,
        { 'X-Buyer-Id': occupied.buyer, 'Idempotency-Key': randomUUID() });
    assert.equal(trace.abandonment.status, 200, JSON.stringify(trace.abandonment));
    assert.equal(trace.abandonment.body.status, 'ABANDONED');
    const released = await observe('checkout return receipt', sample => sample.receipt);
    assert.equal(released.head, candidate.id);
    assert.equal(released.count, 0);
    assert.ok(released.at < released.expiresAt);
    const attemptedOvertake = await poll(bookingB, trailing);
    assert.equal(attemptedOvertake.status, 200);
    assert.equal(attemptedOvertake.body.status, 'WAITING');
    assert.equal(attemptedOvertake.body.position, 2);
    assertNoAdmission(attemptedOvertake.body);
    assert.ok(performance.now() < nextPollAt, 'FIFO fixture must finish before the hinted poll is due');
    await delay(nextPollAt - performance.now());
    // Node rounds timer delays down. Wait out any fractional remainder before sending.
    while (performance.now() < nextPollAt) await delay(1);
    trace.interPollMs = performance.now() - sentAt;
    const admissionRequest = newPoll(candidate);
    const admission = await poll(bookingB, candidate, admissionRequest);
    assert.equal(admission.status, 200);
    assert.equal(admission.body.status, 'ADMITTED');
    assert.equal(admission.body.nextPollAfterMs, undefined);
    assert.equal(Date.parse(admission.body.purchaseDeadline) - Date.parse(admission.body.admittedAt), 300_000);
    const confirmed = await observe('first confirmed admission', sample => sample.status === 'ADMITTED');
    const lastAbsent = trace.samples.findLast(sample => !sample.receipt);
    trace.returnTiming = { lastAbsent, released, confirmed,
        observationMs: released.at - lastAbsent.at, upperBoundMs: confirmed.at - lastAbsent.at };
    assert.ok(trace.returnTiming.upperBoundMs <= 12_500, JSON.stringify(trace.returnTiming));
    assert.equal(confirmed.count, 1);
    assert.equal(confirmed.head, trailing.id);

    assert.deepEqual(await poll(bookingA, candidate, admissionRequest), admission);
    assert.deepEqual(await poll(bookingA, candidate, request), initial);
    const repeated = await poll(bookingB, candidate);
    assert.equal(repeated.status, 200);
    assertSameAdmission(repeated.body, admission.body);
    trace.database = await database(candidate.id);
    assert.equal(trace.database.preparation.status, 'ADMITTED');
    assert.equal(trace.database.reservation.id, admission.body.reservationId);
    assert.equal(Date.parse(trace.database.reservation.deadline), Date.parse(admission.body.purchaseDeadline));
    const rows = await sql(`SELECT count(*) FROM reservation_state WHERE screening_id=${quote(screeningId)}`);
    assert.equal(rows, '2');
    assert.deepEqual(await database(trailing.id), { preparation: null, reservation: null });
    assert.equal(await checkoutCount(screeningId), '1');
    trace.reservationRows = Number(rows);
    console.log(`PASS: 100 withdrawals, two Booking JVMs, ${hint} ms hint followed after ${trace.interPollMs.toFixed(1)} ms, checkout return to admission <= ${trace.returnTiming.upperBoundMs.toFixed(1)} ms, 2 reservations and 1 occupied checkout`);
}

async function lastSlotAndReplay(proxy) {
    const event = schedule();
    await publish(event);
    await waitForScreening(event);
    const head = await enqueue(bookingA, event.screeningId);
    const second = await enqueue(bookingB, event.screeningId);
    const path = preparation(head.id);
    const headPoll = newPoll(head);

    const start = proxy.traffic.length;
    const ranksBefore = await rankLookups();
    const missingHead = await poll(bookingB, second);
    assert.equal(missingHead.status, 200);
    assert.equal(missingHead.body.status, 'WAITING');
    assert.equal(missingHead.body.position, 2);
    assert.equal(proxy.traffic.length, start, 'Ordinary waiting poll called availability');
    const rankDelta = (await rankLookups()) - ranksBefore;
    assert.equal(rankDelta, 1, 'Ordinary waiting poll should call ZRANK once');

    const readGate = proxy.pause('GET', path);
    const allowPrepareReplay = proxy.dropOnce('PUT', path);
    const allowConfirmationReplay = proxy.dropOnce('PUT', `${path}/confirmation`);
    const [pending, waiting] = await Promise.all([poll(bookingA, head, headPoll), poll(bookingB, second)]);
    assert.equal(pending.status, 200);
    assert.equal(waiting.status, 200);
    const lostPrepare = await lost(proxy, 'PUT', path);
    assert.equal(JSON.parse(lostPrepare.upstreamBody).status, 'PREPARED');
    assert.equal(pending.body.status, 'PREPARING');
    assertNoAdmission(pending.body);
    assert.equal(waiting.body.status, 'WAITING');
    assert.equal(await entryStatus(head.id), 'PREPARING');
    assert.equal(await checkoutCount(event.screeningId), '1');
    const prepared = await database(head.id);
    assert.equal(prepared.preparation.status, 'PREPARED');
    assert.equal(prepared.preparation.reservation_id, null);
    assert.equal(prepared.preparation.purchase_deadline, null);
    assert.equal(prepared.reservation, null);

    const barrier = schedule();
    await publish(event, barrier);
    await waitForScreening(barrier);
    assert.equal(await checkoutCount(event.screeningId), '1');
    assert.equal(await redis('ZRANGE', waitingKey(event.screeningId), '0', '-1'), second.id);
    assert.equal(await entryStatus(head.id), 'PREPARING');

    allowPrepareReplay();
    readGate.release();
    const firstConfirmation = await lost(proxy, 'PUT', `${path}/confirmation`);
    const committed = JSON.parse(firstConfirmation.upstreamBody);
    assert.equal(committed.status, 'ADMITTED');
    assert.ok(Date.parse(committed.admittedAt) >= Date.parse(lostPrepare.upstreamRespondedAt));
    assert.equal(Date.parse(committed.purchaseDeadline) - Date.parse(committed.admittedAt), 300_000);
    const recovered = await eventually('admission recovery on the other JVM', async () => {
        const request = newPoll(head);
        const result = await poll(bookingB, head, request);
        return result.status === 200 && result.body?.status === 'ADMITTED' && { request, result };
    });
    allowConfirmationReplay();
    assertSameAdmission(recovered.result.body, committed);
    assert.deepEqual(await poll(bookingA, head, recovered.request), recovered.result);
    assert.deepEqual(await poll(bookingB, head, headPoll), pending);
    const original = await database(head.id);
    assert.equal(original.preparation.status, 'ADMITTED');
    assert.equal(original.reservation.id, committed.reservationId);
    assert.equal(Date.parse(original.reservation.deadline), Date.parse(committed.purchaseDeadline));
    assert.equal(await checkoutCount(event.screeningId), '1');

    const afterConfirmation = await http(availability, 'DELETE',
        `${path}?${new URLSearchParams({ screeningId: event.screeningId, buyerId: head.buyer })}`);
    assert.equal(afterConfirmation.status, 409);
    assert.equal(afterConfirmation.body.code, 'ADMISSION_ALREADY_CONFIRMED');
    assert.equal(afterConfirmation.body.details.reservationId, committed.reservationId);
    assertSameAdmission((await poll(bookingB, head, recovered.request)).body, committed);
    evidence.cases.lastSlotAndReplay = { event, prepared, confirmed: original, afterConfirmation, rankDelta,
        waitingEntryId: second.id };
}

async function delayedPreparation(proxy, byClosing) {
    const event = schedule(byClosing ? 18_000 : undefined);
    await publish(event);
    await waitForScreening(event);
    const entrant = await enqueue(bookingA, event.screeningId);
    const path = preparation(entrant.id);
    const putGate = proxy.pause('PUT', path);
    const initialPoll = poll(bookingA, entrant);
    initialPoll.catch(() => {});
    const occupied = await Promise.race([putGate.entered, delay(4000, null, { ref: false })]);
    assert.ok(occupied, 'Booking never sent the initial prepare request');
    const pending = await initialPoll;
    assert.equal(pending.status, 200);
    assert.equal(pending.body.status, 'PREPARING');
    assertNoAdmission(pending.body);
    assert.equal((await http(availability, 'GET', path)).status, 404);
    const missing = await eventually('booking lookup of the unknown preparation', () => proxy.traffic.find(record =>
        record.method === 'GET' && record.path === path && record.upstreamStatus === 404));
    assert.equal(await checkoutCount(event.screeningId), '1');
    assert.equal(await entryStatus(entrant.id), 'PREPARING');

    // Keep all recovery lookups away from the committed close until the held slot has been observed.
    const getGate = proxy.pause('GET', path, 200);
    const allowCloseReplay = proxy.dropOnce('DELETE', path);
    if (byClosing) {
        const msToClose = Date.parse(event.closesAt) - Date.now();
        assert.ok(msToClose > 0, 'Fixture did not acquire the slot before closing');
        await delay(msToClose);
        await poll(bookingB, entrant);
    } else {
        const withdrawal = await http(bookingB, 'DELETE', entrant.path, entrant.headers);
        assert.equal(withdrawal.status, 202);
    }
    const lostClose = await lost(proxy, 'DELETE', path);
    assert.equal(JSON.parse(lostClose.upstreamBody).status, 'CLOSED');
    if (byClosing) assert.ok(Date.parse(lostClose.startedAt) >= Date.parse(event.closesAt));
    assert.equal(await checkoutCount(event.screeningId), '1', 'Released before the close result was visible');
    const closed = await database(entrant.id);
    assert.equal(closed.preparation.status, 'CLOSED');
    assert.equal(closed.preparation.admitted_at, null);
    assert.equal(closed.preparation.reservation_id, null);
    assert.equal(closed.preparation.purchase_deadline, null);
    assert.equal(closed.reservation, null);

    putGate.release();
    const late = await eventually('late prepare after committed close', () => proxy.traffic.find(record =>
        record.method === 'PUT' && record.path === path && record.upstreamBody));
    assert.equal(JSON.parse(late.upstreamBody).status, 'CLOSED');
    getGate.release();
    await eventually('single slot return', async () => (await checkoutCount(event.screeningId)) === '0');
    allowCloseReplay();
    const ended = await http(bookingA, 'GET', entrant.path, entrant.headers);
    assert.equal(ended.status, 200);
    assert.equal(ended.body.status, 'ENDED');
    assertNoAdmission(ended.body);
    await http(bookingB, 'DELETE', entrant.path, entrant.headers);
    assert.equal(await checkoutCount(event.screeningId), '0');
    assert.equal(await redis('GET', `booking:buyer:${entrant.buyer}`), '');
    const stock = await redis('HMGET', `ticket:screening:${event.screeningId}:stock`, 'available', 'held');
    assert.equal(stock, '10\n0');
    const sold = await sql(`SELECT sold_quantity FROM screening_stock WHERE screening_id=${quote(event.screeningId)}`);
    assert.equal(sold, '0');
    const saleRows = await sql(`SELECT count(*) FROM screening_sale WHERE screening_id=${quote(event.screeningId)}`);
    assert.equal(saleRows, '0');
    assert.deepEqual(await database(entrant.id), closed);
    evidence.cases[byClosing ? 'screeningClose' : 'withdrawal'] = { event, missing, closed, ended, sold, saleRows, stock };
}

async function withdrawalAfterConfirmedReplyLoss(proxy) {
    const event = schedule();
    await publish(event);
    await waitForScreening(event);
    const entrant = await enqueue(bookingA, event.screeningId);
    const path = preparation(entrant.id);
    const lookup = proxy.pause('GET', path);
    const allowConfirmationReplay = proxy.dropOnce('PUT', `${path}/confirmation`);
    const pending = await poll(bookingA, entrant);
    assert.equal(pending.status, 200);
    assert.equal(pending.body.status, 'PREPARING');
    assertNoAdmission(pending.body);
    const confirmation = JSON.parse((await lost(proxy, 'PUT', `${path}/confirmation`)).upstreamBody);
    assert.equal(confirmation.status, 'ADMITTED');
    const original = await database(entrant.id);
    assert.equal(original.reservation.id, confirmation.reservationId);
    assert.equal(original.preparation.status, 'ADMITTED');
    assert.equal(await entryStatus(entrant.id), 'PREPARING');

    const withdrawal = await http(bookingB, 'DELETE', entrant.path, entrant.headers);
    assert.equal(withdrawal.status, 202);
    assertNoAdmission(withdrawal.body);
    assert.equal(await entryStatus(entrant.id), 'PREPARATION_CLOSING');
    assert.equal(await checkoutCount(event.screeningId), '1');
    lookup.release();
    const abandonmentPath = `/api/v1/reservations/${confirmation.reservationId}/abandonment`;
    const abandoned = await eventually('withdrawal committed on the original reservation', async () => {
        const raw = await sql(`SELECT json_build_object('status', state::jsonb->>'status',
            'abandonmentRequested', work::jsonb->'abandonmentRequested')
            FROM reservation_state WHERE reservation_id=${quote(confirmation.reservationId)}`);
        const state = JSON.parse(raw);
        return state.status === 'ABANDONED' && state.abandonmentRequested && state;
    });
    const handoff = await eventually('successful HTTP handoff of withdrawal', () => proxy.traffic.find(record =>
        record.method === 'POST' && record.path === abandonmentPath && record.upstreamStatus === 200));
    allowConfirmationReplay();
    const recovered = await http(bookingB, 'GET', entrant.path, entrant.headers);
    assert.equal(recovered.status, 200);
    assertSameAdmission(recovered.body, confirmation);
    const count = await checkoutCount(event.screeningId);
    assert.equal(count, '1');
    assert.deepEqual(await database(entrant.id), original);
    evidence.cases.withdrawalAfterConfirmedReplyLoss = { event, confirmation, withdrawal, handoff, abandoned, recovered, count };
}

async function readinessRequired(proxy) {
    const event = schedule();
    await publish(event);
    await waitForScreening(event);
    const id = event.screeningId;
    assert.equal(await redis('UNLINK', stockKey(id)), '1');
    const unavailable = await http(availability, 'GET', readiness(id));
    assert.equal(unavailable.status, 200);
    assert.equal(unavailable.body.status, 'PREPARING');
    const buyer = randomUUID();
    const result = await http(bookingB, 'POST', `/api/v1/screenings/${id}/queue-entries`,
        { 'X-Buyer-Id': buyer, 'Idempotency-Key': buyer });
    assert.equal(result.status, 503, JSON.stringify(result));
    assert.deepEqual(result.body, { code: 'UNAVAILABLE', message: 'UNAVAILABLE' });
    assert.equal(await redis('GET', readinessKey(id)), String(event.totalAllocation));
    assert.equal(await redis('ZCARD', waitingKey(id)), '0');
    assert.equal(await checkoutCount(id), '0');
    assert.equal(proxy.traffic.some(record => record.path === readiness(id)), false);
    evidence.cases.readinessRequired = { event, unavailable, result };
}

async function httpContract(proxy) {
    const event = schedule();
    const responses = {};
    const fallback = {};
    evidence.cases.httpContract = { event, responses, fallback };

    async function request(name, status, method, path, headers, payload, location = null) {
        const response = await wireHttp(bookingA, method, path, headers, payload);
        responses[name] = response;
        assert.equal(response.status, status, name);
        assert.equal(response.contentType, 'application/json', name);
        assert.equal(response.location, location, name);
        return response.body;
    }

    async function problem(name, status, code, method, path, headers, payload) {
        const body = await request(name, status, method, path, headers, payload);
        assert.deepEqual(body, { code, message: code }, name);
    }

    const buyer = randomUUID();
    const joinPath = `/api/v1/screenings/${event.screeningId}/queue-entries`;
    const joinHeaders = { 'X-Buyer-Id': buyer, 'Idempotency-Key': randomUUID() };
    assert.equal(await redis('EXISTS', admissionKey(event.screeningId)), '0');
    await problem('unknownScreening', 404, 'NOT_FOUND', 'POST', joinPath, joinHeaders);

    const unready = schedule();
    const unreadyId = unready.screeningId;
    await redis('HSET', admissionKey(unreadyId), 'opensAt', String(Date.parse(unready.opensAt)),
        'closesAt', String(Date.parse(unready.closesAt)), 'waitingLimit', '100', 'capacity', '1',
        'checkoutCount', '0', 'lastIssuedNumber', '0');
    await redis('HSET', stockKey(unreadyId), 'total', String(unready.totalAllocation),
        'available', String(unready.totalAllocation), 'held', '0');
    assert.equal(await redis('EXISTS', readinessKey(unreadyId)), '0');
    await problem('stockWithoutReadinessProof', 503, 'UNAVAILABLE', 'POST',
        `/api/v1/screenings/${unreadyId}/queue-entries`, joinHeaders);
    assert.equal(await redis('HGET', admissionKey(unreadyId), 'lastIssuedNumber'), '0');
    assert.equal(await redis('ZCARD', waitingKey(unreadyId)), '0');
    assert.equal(await redis('EXISTS', `booking:buyer:${buyer}`), '0');

    await publish(event);
    await waitForScreening(event);
    const created = await wireHttp(bookingA, 'POST', joinPath, joinHeaders);
    responses.created = created;
    assert.equal(created.status, 201);
    assert.equal(created.contentType, 'application/json');
    assert.deepEqual(Object.keys(created.body).sort(), ['entry', 'queueToken']);
    const { entry, queueToken } = created.body;
    assert.match(queueToken, /^.+$/);
    assert.match(entry.entryId, /^.+$/);
    const path = `/api/v1/queue-entries/${entry.entryId}`;
    assert.equal(created.location, path);
    const identity = { entryId: entry.entryId, screeningId: event.screeningId, queueNumber: 1 };
    const headers = { 'X-Buyer-Id': buyer, 'X-Queue-Token': queueToken };
    const pollHeaders = { ...headers, 'Idempotency-Key': randomUUID() };
    const pollPath = `${path}/poll`;

    const assertWaiting = body => {
        const { observedAt, lastRenewedAt, queueExpiresAt, ...view } = body;
        assert.deepEqual(view, { ...identity, status: 'WAITING', position: 1 });
        for (const timestamp of [observedAt, lastRenewedAt, queueExpiresAt]) {
            assert.ok(Number.isFinite(Date.parse(timestamp)), JSON.stringify(body));
        }
    };
    const assertPreparing = (body, status) => {
        const { observedAt, ...view } = body;
        assert.ok(Number.isFinite(Date.parse(observedAt)), JSON.stringify(body));
        assert.deepEqual(view, { ...identity, status });
    };
    assertWaiting(entry);
    const replay = await request('joinReplay', 200, 'POST', joinPath, joinHeaders);
    assert.deepEqual(Object.keys(replay).sort(), ['entry', 'queueToken']);
    assert.equal(replay.queueToken, queueToken);
    assertWaiting(replay.entry);
    assert.equal(await redis('HGET', admissionKey(event.screeningId), 'lastIssuedNumber'), '1');
    assert.equal(await redis('ZCARD', waitingKey(event.screeningId)), '1');
    const readinessRequests = proxy.traffic.filter(record => record.path.endsWith('/readiness'));
    evidence.cases.httpContract.bookingReadinessCalls = readinessRequests;
    assert.deepEqual(readinessRequests, [], 'Booking contacted the availability readiness endpoint during join');
    assertWaiting(await request('get', 200, 'GET', path, headers));
    fallback.unsupportedMethod = await wireHttp(bookingA, 'PATCH', path,
        { ...headers, Accept: 'application/json' }, undefined, { diagnostic: true });
    fallback.unsupportedMediaType = await wireHttp(bookingA, 'POST', pollPath,
        { ...pollHeaders, Accept: 'application/json', 'Content-Type': 'text/plain' }, 'unsupported', { diagnostic: true });
    for (const [response, status, error, responsePath] of [
        [fallback.unsupportedMethod, 405, 'Method Not Allowed', path],
        [fallback.unsupportedMediaType, 415, 'Unsupported Media Type', pollPath]
    ]) {
        assert.equal(response.status, status);
        assert.equal(response.headers['content-type'], 'application/json');
        const { timestamp, ...body } = response.body;
        assert.ok(Number.isFinite(Date.parse(timestamp)));
        assert.deepEqual(body, { status, error, path: responsePath });
    }
    assert.deepEqual(fallback.unsupportedMethod.headers.allow?.split(',').map(value => value.trim()).sort(),
        ['DELETE', 'GET']);
    assert.deepEqual(fallback.unsupportedMediaType.headers.accept?.split(',').map(value => value.trim()).sort(),
        ['application/*+json', 'application/json']);

    for (const [method, uri, required, payload] of [
        ['POST', joinPath, joinHeaders],
        ['GET', path, headers],
        ['DELETE', path, headers],
        ['POST', pollPath, pollHeaders, { requestedAt: new Date().toISOString() }]
    ]) {
        for (const name of Object.keys(required)) {
            const missing = { ...required };
            delete missing[name];
            await problem(`${method} ${uri} missing ${name}`, 400, 'INVALID_REQUEST', method, uri, missing, payload);
            await problem(`${method} ${uri} blank ${name}`, 400, 'INVALID_REQUEST', method, uri,
                { ...required, [name]: ' ' }, payload);
        }
    }
    for (const [name, payload] of [
        ['missingBody', undefined], ['malformedJson', '{'], ['missingInstant', {}],
        ['nullInstant', { requestedAt: null }], ['malformedInstant', { requestedAt: 'yesterday' }]
    ]) {
        await problem(name, 400, 'INVALID_REQUEST', 'POST', pollPath,
            { ...pollHeaders, 'Content-Type': 'application/json' }, payload);
    }
    const stale = { requestedAt: new Date(Date.now() - 60_000).toISOString() };
    await problem('staleInstant', 400, 'INVALID_REQUEST_TIME', 'POST', pollPath, pollHeaders, stale);
    await problem('invalidToken', 403, 'INVALID_TOKEN', 'GET', path, { ...headers, 'X-Queue-Token': randomUUID() });
    await problem('differentBuyer', 404, 'NOT_FOUND', 'GET', path, { ...headers, 'X-Buyer-Id': randomUUID() });

    const remotePath = preparation(entry.entryId);
    const holdPreparation = proxy.pause('PUT', remotePath);
    const holdWithdrawal = proxy.pause('DELETE', remotePath);
    try {
        const requestedAt = new Date().toISOString().replace(/Z$/, '+00:00');
        const pendingPoll = request('poll', 200, 'POST', pollPath, pollHeaders, { requestedAt });
        pendingPoll.catch(() => {});
        assert.ok(await Promise.race([holdPreparation.entered, delay(4000, null, { ref: false })]),
            'Booking did not submit the preparation');
        assertPreparing(await pendingPoll, 'PREPARING');
        assertPreparing(await request('getWhilePreparing', 200, 'GET', path, headers), 'PREPARING');
        await problem('pollConflict', 409, 'IDEMPOTENCY_CONFLICT', 'POST', pollPath, pollHeaders, stale);
        const withdrawal = await request('pendingWithdrawal', 202, 'DELETE', path, headers, undefined, path);
        assertPreparing(withdrawal, 'PREPARATION_CLOSING');
        assert.ok(await Promise.race([holdWithdrawal.entered, delay(4000, null, { ref: false })]),
            'Booking did not submit the withdrawal');
    } finally {
        holdPreparation.release();
        holdWithdrawal.release();
    }
    await eventually('withdrawal to finish', async () => (await entryStatus(entry.entryId)) === 'ENDED');
    const ended = await request('completedWithdrawal', 200, 'DELETE', path, headers);
    const { observedAt, ...view } = ended;
    assert.ok(Number.isFinite(Date.parse(observedAt)));
    assert.deepEqual(view, { ...identity, status: 'ENDED', reason: 'WITHDRAWN' });
    console.log('PASS: Booking HTTP methods, JSON fields, Instant binding, Location, and error codes');
}

async function singleAndBatchLastSlot(output, prepareGate) {
    const [nodeA, nodeB] = await Promise.all([
        attachWindowGate('booking-a', output),
        attachWindowGate('booking-b', output)
    ]);
    try {
        const event = schedule();
        await publish(event);
        await waitForScreening(event);
        const first = await enqueue(bookingA, event.screeningId);
        const behind = await enqueue(bookingB, event.screeningId);
        const blocker = poll(bookingA, first);
        blocker.catch(() => {});
        // The first batch has reached dispatch without using node A's Redis connection.
        await nodeA.seen();
        const singleGate = prepareGate.hold(first.id);
        let submitted;
        let results;
        try {
            const contenders = Promise.all([poll(bookingA, first), poll(bookingB, first)]);
            contenders.catch(() => {});
            [submitted] = await Promise.all([
                Promise.race([singleGate.entered, delay(4000, null, { ref: false })]), nodeB.seen()
            ]);
            assert.ok(submitted, 'Node A did not submit the single PREPARE command to its Redis connection');
            singleGate.release();
            nodeB.release();
            results = await contenders;
        } finally {
            singleGate.release();
        }
        nodeA.release();
        results.push(await blocker);
        assert.ok(results.every(result => result.status === 200), JSON.stringify(results));
        const confirmed = await eventually('last-slot contender confirmed', async () => {
            const result = await poll(bookingB, first);
            return result.body?.status === 'ADMITTED' && result;
        });
        assert.equal((await poll(bookingA, behind)).body.status, 'WAITING');
        assert.equal(await checkoutCount(event.screeningId), '1');
        assert.equal(await redis('ZRANGE', waitingKey(event.screeningId), '0', '-1'), behind.id);
        const persisted = await database(first.id);
        assert.equal(persisted.reservation.id, confirmed.body.reservationId);
        assert.equal((await database(behind.id)).reservation, null);
        evidence.cases.singleAndBatchLastSlot = { event, nodeA: nodeA.events, nodeB: nodeB.events,
            singlePreparation: submitted, results, persisted };
    } finally {
        nodeA.close();
        nodeB.close();
    }
}

async function crashRecovery(owner, proxy, output, event, committedBeforeCrash) {
    const first = await enqueue(bookingA, event.screeningId);
    const path = preparation(first.id);
    const confirmationPath = `${path}/confirmation`;
    proxy.pause('GET', path);
    let heldConfirmation;
    if (committedBeforeCrash) {
        proxy.dropOnce('PUT', confirmationPath);
    } else {
        heldConfirmation = proxy.pause('PUT', confirmationPath);
    }
    const originalRequest = newPoll(first);
    const pending = await poll(bookingA, first, originalRequest);
    assert.equal(pending.status, 200);
    assert.equal(pending.body.status, 'PREPARING');
    assertNoAdmission(pending.body);
    const before = committedBeforeCrash
        ? await lost(proxy, 'PUT', confirmationPath)
        : await Promise.race([heldConfirmation.entered, delay(1000, null, { ref: false })]);
    assert.ok(before, 'Booking did not attempt confirmation before the kill');
    const beforeDb = await database(first.id);
    assert.equal(beforeDb.preparation.status, committedBeforeCrash ? 'ADMITTED' : 'PREPARED');
    if (committedBeforeCrash) {
        assert.equal(JSON.parse(before.upstreamBody).reservationId, beforeDb.reservation.id);
        assert.ok(beforeDb.preparation.purchase_deadline);
    } else {
        assert.equal(before.upstreamStatus, undefined);
        assert.equal(beforeDb.reservation, null);
        assert.equal(beforeDb.preparation.purchase_deadline, null);
    }
    const entryKey = `booking:entry:${first.id}`;
    assert.equal(await entryStatus(first.id), 'PREPARING');
    const authorizedAt = await redis('HGET', entryKey, 'admittedAt');
    assert.match(authorizedAt, /^\d+$/);
    assert.equal(await redis('HGET', entryKey, 'purchaseDeadline'), '');
    const behind = await enqueue(bookingA, event.screeningId);
    const beforeCount = await checkoutCount(event.screeningId);
    assert.equal(beforeCount, '1');

    const pollCountBeforeCrash = evidence.polls.length;
    const exit = once(owner, 'exit');
    assert.equal(owner.kill('SIGKILL'), true);
    const [exitCode, exitSignal] = await exit;
    const stoppedAt = new Date().toISOString();
    assert.equal(exitSignal, 'SIGKILL');
    proxy.close();
    const downCount = await checkoutCount(event.screeningId);
    const downStatus = await entryStatus(first.id);
    const duringShutdown = await database(first.id);
    assert.equal(downCount, '1');
    assert.equal(downStatus, 'PREPARING');
    assert.deepEqual(duringShutdown, beforeDb);

    const replacementProxy = await newProxy();
    const replacement = startBookingJvm(committedBeforeCrash ? 'booking-after-commit-restart' : 'booking-after-prepare-restart',
        28182, replacementProxy, output);
    await waitForJvm(replacement, bookingA, output);
    assert.notEqual(replacement.pid, owner.pid);

    // The new JVM must advance Redis on its own before any further buyer requests.
    await eventually('scheduled recovery after replacement', async () => (await entryStatus(first.id)) === 'ADMITTED');
    const pollCountAfterWorkerRecovery = evidence.polls.length;
    assert.equal(pollCountAfterWorkerRecovery, pollCountBeforeCrash);
    const workerLookup = replacementProxy.traffic.find(record => record.method === 'GET' && record.path === path
        && record.upstreamStatus === 200);
    assert.ok(workerLookup, 'The replacement JVM did not check the durable preparation');
    const durable = await database(first.id);
    assert.equal(durable.preparation.status, 'ADMITTED');
    assert.equal(durable.preparation.reservation_id, durable.reservation.id);
    assert.equal(Date.parse(durable.preparation.admitted_at), Number(authorizedAt));
    const expectedDeadline = Math.min(Number(authorizedAt) + 300_000, Date.parse(event.closesAt));
    assert.equal(Date.parse(durable.reservation.deadline), expectedDeadline);
    assert.equal(Date.parse(durable.preparation.purchase_deadline), expectedDeadline);
    if (committedBeforeCrash) {
        assert.deepEqual(durable, beforeDb);
        assert.equal(replacementProxy.traffic.some(record => record.method === 'PUT' && record.path === confirmationPath), false);
    } else {
        assert.equal(before.upstreamStatus, undefined, 'The stopped JVM sent its held confirmation');
        assert.ok(replacementProxy.traffic.some(record => record.method === 'PUT' && record.path === confirmationPath
            && record.upstreamStatus === 200));
    }

    const postRecoveryRequest = newPoll(first);
    const postRecovery = await poll(bookingA, first, postRecoveryRequest);
    assert.equal(postRecovery.status, 200);
    assertSameAdmission(postRecovery.body, { reservationId: durable.reservation.id,
        admittedAt: durable.preparation.admitted_at, purchaseDeadline: durable.preparation.purchase_deadline });
    assert.deepEqual(await poll(bookingA, first, originalRequest), pending);
    assert.deepEqual(await poll(bookingA, first, postRecoveryRequest), postRecovery);
    const next = await poll(bookingA, behind);
    assert.equal(next.status, 200);
    assert.equal(next.body.status, 'WAITING');
    const confirmedRows = await sql(`SELECT count(*) FROM reservation_state WHERE screening_id=${quote(event.screeningId)}`);
    assert.equal(confirmedRows, '1');
    const afterCount = await checkoutCount(event.screeningId);
    assert.equal(afterCount, '1');
    assert.deepEqual(await database(first.id), durable);
    const name = committedBeforeCrash ? 'restartAfterConfirmationCommit' : 'restartAfterPreparation';
    evidence.cases[name] = { event, oldPid: owner.pid, exitCode, exitSignal, stoppedAt, newPid: replacement.pid,
        authorizedAt, beforeCount, downCount, afterCount, downStatus, beforeDb, duringShutdown, durable, confirmedRows,
        pollCountBeforeCrash, pollCountAfterWorkerRecovery, workerLookup, postRecovery, next, oldTraffic: proxy.traffic,
        replacementTraffic: replacementProxy.traffic };
    return { owner: replacement, proxy: replacementProxy };
}

await Promise.all([access(values['booking-jar']), access(values['availability-jar'])]);
const output = await mkdtemp(join(tmpdir(), 'booking-verification-'));
console.log(`Evidence: ${output}\nCompose project: ${project}`);
try {
    await docker(['up', '-d', '--wait', '--wait-timeout', '120']);
    const proxy = await newProxy();
    const prepareGate = modes.some(mode => values[mode]) ? null : await startPrepareGate(ports.redis);
    if (prepareGate) proxies.push(prepareGate);
    evidence.proxy = proxy.traffic;
    const availabilityJvm = startJvm('availability', values['availability-jar'], ports.availability, ['--ticketing.admission.mode=split',
        // Keep the default admission cases at the handoff boundary. Adaptive polling exercises the return itself.
        ...(modes.some(mode => values[mode]) ? [] : ['--ticketing.checkout-release.registration-delay-ms=600000']),
        `--spring.datasource.url=jdbc:postgresql://127.0.0.1:${ports.postgres}/ticket_availability`,
        '--spring.datasource.username=postgres', '--spring.datasource.password=booking-verification'], output);
    const owner = startBookingJvm('booking-a', ports.bookingA, proxy, output, prepareGate?.port);
    const startup = [waitForJvm(availabilityJvm, availability, output), waitForJvm(owner, bookingA, output)];
    if (!values['restart-only'] && !values['http-contract-only']) {
        const other = startBookingJvm('booking-b', ports.bookingB, proxy, output);
        startup.push(waitForJvm(other, bookingB, output));
    }
    await Promise.all(startup);
    assert.equal(new Set(children.map(child => child.pid)).size, startup.length);
    assert.ok(children.every(child => child.pid && child.exitCode === null));
    if (values['http-contract-only']) {
        await httpContract(proxy);
    } else if (values['adaptive-poll-only']) {
        await adaptivePollAfterWithdrawals();
    } else if (values['restart-only']) {
        // Project both schedules while the original Kafka group member is alive.
        const prepareScreening = schedule();
        const confirmedScreening = schedule(120_000);
        await publish(prepareScreening, confirmedScreening);
        await Promise.all([waitForScreening(prepareScreening), waitForScreening(confirmedScreening)]);
        const afterPreparation = await crashRecovery(owner, proxy, output, prepareScreening, false);
        await crashRecovery(afterPreparation.owner, afterPreparation.proxy, output, confirmedScreening, true);
        console.log('PASS: two SIGKILL/restart recovery cases, original timestamps and reservation, slot counted once');
    } else {
        await lastSlotAndReplay(proxy);
        await withdrawalAfterConfirmedReplyLoss(proxy);
        await delayedPreparation(proxy, false);
        await delayedPreparation(proxy, true);
        await readinessRequired(proxy);
        await singleAndBatchLastSlot(output, prepareGate);
        console.log('PASS: two booking JVMs, last slot, prepare/confirm/close reply loss, replay, withdrawal before and after confirmation, closing, readiness, single/batch fallback race');
    }
} catch (error) {
    evidence.failure = error.stack;
    throw error;
} finally {
    for (const proxy of proxies) proxy.close();
    await Promise.all(children.filter(child => child.pid && child.exitCode === null && child.signalCode === null)
        .map(child => { const exited = once(child, 'exit'); child.kill(); return exited; }));
    try {
        await docker(['down', '--volumes', '--remove-orphans']);
    } catch (error) {
        evidence.cleanupFailure = error.stack;
        console.error(`Cleanup of ${project} failed`, error);
        process.exitCode = 1;
    } finally {
        await writeFile(join(output, 'evidence.json'), JSON.stringify(evidence, null, 2) + '\n');
    }
}
