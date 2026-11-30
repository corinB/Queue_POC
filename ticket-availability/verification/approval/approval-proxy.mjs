import { once } from 'node:events';
import { createServer } from 'node:http';

export async function startApprovalProxy(upstream) {
    const traffic = [];
    const gates = [];
    const server = createServer(async (request, reply) => {
        const path = new URL(request.url, upstream).pathname;
        const record = { method: request.method, path };
        traffic.push(record);
        try {
            const chunks = [];
            for await (const chunk of request) chunks.push(chunk);
            const upstreamReply = await fetch(upstream + request.url, {
                method: request.method,
                headers: request.headers['content-type'] ? { 'Content-Type': request.headers['content-type'] } : {},
                body: chunks.length ? Buffer.concat(chunks) : undefined,
                signal: AbortSignal.timeout(12_000)
            });
            const raw = await upstreamReply.text();
            record.upstreamStatus = upstreamReply.status;
            record.upstreamBody = raw && JSON.parse(raw);
            record.upstreamLocation = upstreamReply.headers.get('location');
            const gate = gates.find(gate => gate.matches(record));
            if (gate) {
                gate.arrival.resolve(record);
                if (await gate.continuation.promise === 'drop') {
                    record.responseLost = true;
                    reply.destroy();
                    return;
                }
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
        pause(matches) {
            const arrival = Promise.withResolvers();
            const continuation = Promise.withResolvers();
            gates.push({ matches, arrival, continuation });
            return { entered: arrival.promise, release: continuation.resolve };
        },
        close() {
            for (const gate of gates) gate.continuation.resolve('drop');
            server.close();
            server.closeAllConnections();
        }
    };
}
