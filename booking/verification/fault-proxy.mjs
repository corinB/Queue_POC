import { createServer } from 'node:http';
import { once } from 'node:events';
import { createConnection, createServer as createTcpServer } from 'node:net';

export async function startFaultProxy(upstream) {
    const gates = [];
    const drops = [];
    const traffic = [];
    let closing = false;
    const server = createServer(async (request, reply) => {
        const { method, url } = request;
        const path = new URL(url, upstream).pathname;
        const matches = rule => rule.method === method && rule.path === path;
        const record = { method, path, startedAt: new Date().toISOString() };
        traffic.push(record);
        const chunks = [];
        try {
            for await (const chunk of request) chunks.push(chunk);
            const fault = drops.find(matches);
            const drop = fault && !fault.used;
            if (drop) fault.used = true;
            else if (fault) await fault.released.promise;
            for (const gate of gates.filter(rule => !rule.upstreamStatus && matches(rule))) {
                gate.entered.resolve(record);
                await gate.released.promise;
            }
            if (closing) return;
            const body = chunks.length ? Buffer.concat(chunks) : undefined;
            const forwarded = ['content-type', 'x-buyer-id', 'idempotency-key'];
            const headers = Object.fromEntries(forwarded.filter(name => request.headers[name])
                .map(name => [name, request.headers[name]]));
            const upstreamReply = await fetch(upstream + url, {
                method, headers, body, signal: AbortSignal.timeout(5000), redirect: 'manual'
            });
            const raw = await upstreamReply.text();
            record.upstreamStatus = upstreamReply.status;
            record.upstreamBody = raw;
            record.upstreamRespondedAt = new Date().toISOString();
            for (const gate of gates.filter(rule => rule.upstreamStatus === upstreamReply.status && matches(rule))) {
                gate.entered.resolve(record);
                await gate.released.promise;
            }
            if (drop && upstreamReply.ok) {
                record.responseLost = true;
                // The client reaches its read timeout before the socket is closed, preventing an EOF retry.
                setTimeout(() => reply.destroy(), 1500).unref();
                return;
            }
            for (const header of ['content-type', 'location']) {
                const value = upstreamReply.headers.get(header);
                if (value) reply.setHeader(header, value);
            }
            reply.writeHead(upstreamReply.status).end(raw);
        } catch (error) {
            record.error = String(error);
            reply.writeHead(502).end();
        }
    });
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    return {
        url: `http://127.0.0.1:${server.address().port}`,
        traffic,
        pause(method, path, upstreamStatus) {
            const entered = Promise.withResolvers();
            const released = Promise.withResolvers();
            gates.push({ method, path, upstreamStatus, entered, released });
            return { entered: entered.promise, release: released.resolve };
        },
        dropOnce(method, path) {
            const released = Promise.withResolvers();
            drops.push({ method, path, used: false, released });
            return released.resolve;
        },
        close() {
            closing = true;
            for (const gate of gates) gate.released.resolve();
            for (const fault of drops) fault.released.resolve();
            server.close();
            server.closeAllConnections();
        }
    };
}

function redisCommand(buffer) {
    const countEnd = buffer.indexOf('\r\n');
    if (countEnd === -1) return;
    const count = Number(buffer.toString('ascii', 1, countEnd));
    if (buffer[0] !== 42 || !Number.isSafeInteger(count) || count < 1) throw new Error('Expected a Redis command array');
    const args = [];
    let offset = countEnd + 2;
    for (let index = 0; index < count; index++) {
        const lengthEnd = buffer.indexOf('\r\n', offset);
        if (lengthEnd === -1) return;
        const length = Number(buffer.toString('ascii', offset + 1, lengthEnd));
        if (buffer[offset] !== 36 || !Number.isSafeInteger(length) || length < 0) {
            throw new Error('Expected a Redis command argument');
        }
        const start = lengthEnd + 2;
        offset = start + length + 2;
        if (offset > buffer.length) return;
        args.push(buffer.subarray(start, offset - 2));
    }
    return { args, end: offset };
}

export async function startPrepareGate(redisPort) {
    const clients = new Set();
    let armed;
    const server = createTcpServer(client => {
        const upstream = createConnection({ host: '127.0.0.1', port: redisPort });
        clients.add(client);
        client.on('error', () => upstream.destroy());
        client.on('close', () => { clients.delete(client); upstream.destroy(); });
        upstream.on('error', () => client.destroy());
        upstream.on('close', () => client.destroy());
        upstream.pipe(client);

        let buffered = Buffer.alloc(0);
        let held = false;
        function forward() {
            try {
                while (buffered.length && !held) {
                    const parsed = redisCommand(buffered);
                    if (!parsed) return;
                    const frame = buffered.subarray(0, parsed.end);
                    buffered = buffered.subarray(parsed.end);
                    const command = parsed.args[0].toString('ascii').toUpperCase();
                    const matches = armed && !armed.forward && (command === 'EVAL' || command === 'EVALSHA')
                        && parsed.args[2]?.toString() === '1'
                        && parsed.args[3]?.toString() === 'booking:preparation:due'
                        && parsed.args[4]?.toString() === 'PREPARE' && parsed.args[5]?.toString() === armed.entryId;
                    if (!matches) {
                        upstream.write(frame);
                        continue;
                    }
                    const call = { command, operation: 'PREPARE', entryId: armed.entryId, receivedAt: new Date().toISOString() };
                    held = true;
                    // Keep later commands on this socket behind the held command so Redis replies stay ordered.
                    client.pause();
                    armed.forward = () => {
                        call.releasedAt = new Date().toISOString();
                        if (client.destroyed || upstream.destroyed) return;
                        upstream.write(frame);
                        held = false;
                        forward();
                        client.resume();
                    };
                    armed.entered.resolve(call);
                }
            } catch (error) {
                client.destroy(error);
            }
        }
        client.on('data', chunk => {
            buffered = buffered.length ? Buffer.concat([buffered, chunk]) : chunk;
            forward();
        });
    });
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    return {
        port: server.address().port,
        hold(entryId) {
            if (armed) throw new Error('A Redis preparation gate is already armed');
            const gate = { entryId, entered: Promise.withResolvers() };
            armed = gate;
            return {
                entered: gate.entered.promise,
                release() {
                    if (armed !== gate) return;
                    armed = undefined;
                    gate.forward?.();
                }
            };
        },
        close() {
            for (const client of clients) client.destroy();
            server.close();
        }
    };
}
