import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import test from 'node:test';

const collector = fileURLToPath(new URL('../stage3/NginxStderr.mjs', import.meta.url));
const container = 'af12d345ecd6';

function frame(channel, text) {
    const body = Buffer.from(text);
    const header = Buffer.alloc(8);
    header[0] = channel;
    header.writeUInt32BE(body.length, 4);
    return Buffer.concat([header, body]);
}

async function until(read) {
    for (let attempt = 0; attempt < 150; attempt++) {
        const result = await read();
        if (result) return result;
        await delay(20);
    }
    assert.fail('Collector state did not arrive');
}

async function createFixture(t) {
    const directory = await mkdtemp(join(tmpdir(), 'stage3-stderr-'));
    const pipe = process.platform === 'win32' ? '\\\\.\\pipe\\stage3-stderr-' + randomUUID() : join(directory, 'docker.sock');
    const output = join(directory, 'error.log');
    const stop = join(directory, 'stop');
    const requestReceived = Promise.withResolvers();
    const server = createServer((request, response) => requestReceived.resolve({ request, response }));
    server.listen(pipe);
    await once(server, 'listening');
    const child = spawn(process.execPath, [collector, pipe, container, output, stop], {
        stdio: ['ignore', 'ignore', 'pipe'], windowsHide: true
    });
    const exited = once(child, 'exit');
    let errors = '';
    child.stderr.on('data', chunk => { errors += chunk; });
    t.after(async () => {
        child.kill();
        await exited;
        server.closeAllConnections();
        await new Promise(resolve => server.close(resolve));
        await rm(directory, { recursive: true, force: true });
    });
    const coverage = () => readFile(output + '.coverage.json', 'utf8')
        .then(JSON.parse).catch(error => error.code === 'ENOENT' ? null : Promise.reject(error));
    const connected = async () => {
        const result = await Promise.race([requestReceived.promise, exited.then(([code]) => ({ code }))]);
        assert.ok(result.request, 'Collector exited before connecting: ' + errors);
        return result;
    };
    return { connected, coverage, output, stop, exited, errors: () => errors };
}

test('collector waits for Docker response, writes stderr only, and disconnects on the stop file', async t => {
    const fixture = await createFixture(t);
    const { request, response } = await fixture.connected();
    const target = new URL(request.url, 'http://docker');
    assert.equal(target.pathname, '/containers/' + container + '/logs');
    for (const [key, expected] of Object.entries({ stdout: '0', stderr: '1', timestamps: '1', follow: '1' })) {
        assert.equal(target.searchParams.get(key), expected);
    }
    const before = await until(fixture.coverage);
    assert.ok(Date.parse(before.requestedAt));
    assert.equal(before.openedAt, undefined);
    response.writeHead(200);
    response.flushHeaders();
    const opened = await until(async () => {
        const state = await fixture.coverage();
        return state.openedAt && state;
    });
    assert.ok(Date.parse(opened.openedAt) >= Date.parse(before.requestedAt));
    const wire = Buffer.concat([frame(1, 'discard me\n'), frame(2, 'keep me\n')]);
    response.write(wire.subarray(0, 5));
    response.write(wire.subarray(5));
    await until(async () => (await readFile(fixture.output, 'utf8')) === 'keep me\n');
    const disconnected = once(response, 'close');
    await writeFile(fixture.stop, '');
    const [code] = await fixture.exited;
    assert.equal(code, 0, fixture.errors());
    await disconnected;
    const closed = await fixture.coverage();
    assert.equal(closed.stoppedBy, 'sentinel');
    assert.ok(Date.parse(closed.closedAt) >= Date.parse(opened.openedAt));
    assert.equal(closed.error, undefined);
});

test('Docker API rejection is reported without publishing readiness', async t => {
    const fixture = await createFixture(t);
    const { response } = await fixture.connected();
    response.writeHead(404).end();
    const [code] = await fixture.exited;
    assert.equal(code, 1);
    const state = await fixture.coverage();
    assert.equal(state.openedAt, undefined);
    assert.ok(state.closedAt);
    assert.match(state.error, /HTTP 404/);
});

test('an unexpected end leaves a closed, failed coverage record', async t => {
    const fixture = await createFixture(t);
    const { response } = await fixture.connected();
    response.writeHead(200).end(frame(2, 'last line\n'));
    const [code] = await fixture.exited;
    assert.equal(code, 1);
    const state = await fixture.coverage();
    assert.ok(state.openedAt && state.closedAt);
    assert.match(state.error, /ended before shutdown/);
    assert.equal(await readFile(fixture.output, 'utf8'), 'last line\n');
});
