import { createServer } from 'node:http';
import { once } from 'node:events';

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
