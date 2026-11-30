import assert from 'node:assert/strict';
import { appendFile, mkdir, mkdtemp, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { once } from 'node:events';
import test from 'node:test';
import { createTraceServer } from '../stage3/WatchTrace.mjs';

const stamp = '2026-12-10T12:01:02.345Z';
const nginx = stamp + ' 2026/12/10 12:01:02 [error] 7#7: *19 connect() failed (111: Connection refused) while connecting to upstream, client: 192.0.2.1, request: "GET /path?token=SECRET", upstream: "http://192.0.2.2:18185/path?token=SECRET"';
const audit = (type, extra = {}) => 'AUDIT ' + JSON.stringify({ type, recordedAt: stamp,
    route: 'queue_poll', destinationPort: 18180, token: 'SECRET', ...extra });

async function directory(t) {
    const path = await mkdtemp(join(tmpdir(), 'stage3-watch-'));
    t.after(() => rm(path, { recursive: true, force: true }));
    return path;
}

async function listen(t, path) {
    const server = createTraceServer(path);
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    t.after(() => new Promise(resolve => server.close(resolve)));
    return 'http://127.0.0.1:' + server.address().port;
}

test('serves the viewer and refreshes complete filtered traces as files appear', async t => {
    const path = await directory(t);
    const base = await listen(t, path);
    assert.equal((await fetch(base + '/health')).status, 200);
    assert.match(await (await fetch(base + '/')).text(), /진단 로그/);
    const read = async () => (await (await fetch(base + '/api/trace')).json()).entries;
    assert.deepEqual(await read(), []);
    await mkdir(join(path, 'diagnostics'));
    await writeFile(join(path, 'diagnostics', 'nginx-stderr.log'), nginx + '\n');
    const cleanup = audit('purchase_cleanup', { httpStatus: 200, purchaseOutcome: 'incomplete' });
    await writeFile(join(path, 'audit.log'), audit('purchase') + '\n' + cleanup.slice(0, 20));
    assert.deepEqual((await read()).map(entry => entry.source), ['nginx']);
    await appendFile(join(path, 'audit.log'), cleanup.slice(20) + '\n' +
        audit('client_transport_refusal', { k6ErrorCode: 1212 }) + '\n');
    const observed = await read();
    assert.equal(observed.length, 3);
    assert.match(observed.find(entry => entry.source === 'nginx').message, /Connection refused.*18185/);
    assert.match(observed.find(entry => entry.type === 'purchase_cleanup').message, /httpStatus=200/);
    assert.match(observed.find(entry => entry.type === 'client_transport_refusal').message, /k6ErrorCode=1212/);
    assert.doesNotMatch(JSON.stringify(observed), /SECRET/);
});

test('reads only a bounded recent tail and can show a historical Nginx snapshot', async t => {
    const path = await directory(t);
    const base = await listen(t, path);
    await writeFile(join(path, 'audit.log'), audit('client_transport_refusal', { route: 'too_old' }) + '\n' +
        ('unrelated noise\n'.repeat(7000)) + audit('purchase_cleanup', { route: 'recent' }) + '\n');
    await writeFile(join(path, 'nginx-stable-errors.json'), JSON.stringify({ upstreamErrors: [nginx] }, null, 2));
    const observed = await (await fetch(base + '/api/trace')).json();
    assert.equal(observed.nginxMode, 'snapshot');
    assert.equal(observed.entries.length, 2);
    assert.match(observed.entries.find(entry => entry.source === 'k6').message, /route=recent/);
    assert.doesNotMatch(JSON.stringify(observed.entries), /SECRET|too_old/);
});
