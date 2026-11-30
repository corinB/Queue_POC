import { once } from 'node:events';
import { createConnection, createServer } from 'node:net';

function frameEnd(buffer, start = 0) {
    const lineEnd = buffer.indexOf('\r\n', start);
    if (lineEnd === -1) return null;
    const end = lineEnd + 2;
    const marker = String.fromCharCode(buffer[start]);
    if ('$!='.includes(marker)) {
        const length = Number(buffer.toString('ascii', start + 1, lineEnd));
        if (length < 0) return end;
        const payloadEnd = end + length + 2;
        return payloadEnd <= buffer.length ? payloadEnd : null;
    }
    if ('*%~>'.includes(marker)) {
        const count = Number(buffer.toString('ascii', start + 1, lineEnd)) * (marker === '%' ? 2 : 1);
        let cursor = end;
        for (let index = 0; index < count; index++) {
            cursor = frameEnd(buffer, cursor);
            if (cursor === null) return null;
        }
        return cursor;
    }
    return end;
}

function consume(socket, onFrame) {
    let buffer = Buffer.alloc(0);
    socket.on('data', chunk => {
        buffer = Buffer.concat([buffer, chunk]);
        let end;
        while ((end = frameEnd(buffer)) !== null) {
            const frame = buffer.subarray(0, end);
            buffer = buffer.subarray(end);
            onFrame(frame);
        }
    });
}

export async function startRedisReplyProxy(port) {
    const connections = new Set();
    let fault;
    const server = createServer(client => {
        const upstream = createConnection({ port, host: '127.0.0.1' });
        connections.add(client);
        const queued = [];
        function disconnect() {
            client.destroy();
            upstream.destroy();
            connections.delete(client);
        }
        client.on('error', disconnect);
        upstream.on('error', disconnect);
        client.on('close', disconnect);
        upstream.on('close', disconnect);
        consume(client, frame => {
            const text = frame.toString('utf8');
            const command = text.split('\r\n', 3)[2]?.toUpperCase();
            const target = ['EVAL', 'EVALSHA'].includes(command) && fault && text.includes('\r\n' + fault.key + '\r\n')
                ? { fault, command } : null;
            queued.push(target);
            upstream.write(frame);
        });
        consume(upstream, frame => {
            const target = queued.shift();
            if (target) {
                const { fault, command } = target;
                const response = frame.toString('utf8').trim();
                const call = { command, response };
                fault.calls.push(call);
                if (!fault.dropped && !response.startsWith('-') && !response.startsWith('!')) {
                    fault.dropped = call;
                    call.responseLost = true;
                    fault.arrival.resolve(call);
                    // The command has executed. Break the response path without sending its successful reply.
                    disconnect();
                    return;
                }
            }
            client.write(frame);
        });
    });
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    return {
        port: server.address().port,
        dropReplyForKey(key) {
            const arrival = Promise.withResolvers();
            fault = { key, arrival, calls: [], dropped: null };
            return { calls: fault.calls, entered: arrival.promise };
        },
        close() {
            for (const connection of connections) connection.destroy();
            server.close();
        }
    };
}
