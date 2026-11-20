import { once } from 'node:events';
import { createServer as createControl } from 'node:http';
import { createConnection, createServer } from 'node:net';
import { pathToFileURL } from 'node:url';

const HOST = '127.0.0.1';
const CRLF = '\r\n';

// Redis 7 uses fixed-length RESP frames for the ticket-availability connection and HELLO.
function frameEnd(buffer, start) {
    const lineEnd = buffer.indexOf(CRLF, start);
    if (lineEnd < 0) return -1;
    const type = String.fromCharCode(buffer[start]);
    const body = lineEnd + 2;
    if ('+-:_,#('.includes(type)) return body;

    const size = Number(buffer.toString('ascii', start + 1, lineEnd));
    if (!Number.isSafeInteger(size) || size < -1) throw new Error('Unsupported Redis frame length');
    if (size === -1) return body;
    if ('$!='.includes(type)) return buffer.length >= body + size + 2 ? body + size + 2 : -1;
    if (!'*%~>|'.includes(type)) throw new Error('Unsupported Redis frame type');

    const elements = (type === '%' || type === '|') ? size * 2 : size;
    let end = body;
    for (let index = 0; index < elements; index++) {
        end = frameEnd(buffer, end);
        if (end < 0) return -1;
    }
    return end;
}

function framed(consume, fail) {
    let buffered = Buffer.alloc(0);
    return chunk => {
        try {
            buffered = buffered.length ? Buffer.concat([buffered, chunk]) : chunk;
            let offset = 0;
            while (offset < buffered.length) {
                const end = frameEnd(buffered, offset);
                if (end < 0) break;
                if (consume(buffered.subarray(offset, end)) === false) {
                    buffered = Buffer.alloc(0);
                    return;
                }
                offset = end;
            }
            buffered = buffered.subarray(offset);
        } catch (cause) {
            fail(cause);
        }
    };
}

function batchCommand(frame, key) {
    if (!key || frame[0] !== 42) return undefined;
    const args = [];
    let offset = frame.indexOf(CRLF) + 2;
    while (offset < frame.length) {
        if (frame[offset] !== 36) return undefined;
        const content = frame.indexOf(CRLF, offset) + 2;
        const size = Number(frame.toString('ascii', offset + 1, content - 2));
        if (size < 0) return undefined;
        args.push(frame.toString('utf8', content, content + size));
        offset = content + size + 2;
    }
    const operation = args[0]?.toUpperCase();
    if ((operation !== 'EVAL' && operation !== 'EVALSHA') || args[2] !== '0' || args[3] !== 'ADMIT_BATCH') {
        return undefined;
    }
    for (let index = 10; index + 5 < args.length; index += 6) {
        if (args[index + 3] === key) {
            return {
                key, screeningId: args[4], entryId: args[index], reservationId: args[index + 4],
                resultIndex: (index - 10) / 6
            };
        }
    }
    return undefined;
}

function committed(frame, command) {
    if (frame[0] !== 36) return false;
    const payload = frame.toString('utf8', frame.indexOf(CRLF) + 2, frame.length - 2).split('\n', 1)[0];
    try {
        const result = JSON.parse(payload)[command.resultIndex];
        return result?.code === 'OK' && result.status === 'ADMITTED' && result.reservationId === command.reservationId;
    } catch {
        return false;
    }
}

export async function startProxy({ redisPort = 16379, proxyPort = 26380, controlPort = 26381, dropHoldMs = 3000 } = {}) {
    let armKey;
    let status = { state: 'idle' };
    const downstreams = new Set();
    const proxy = createServer(downstream => {
        downstreams.add(downstream);
        const upstream = createConnection({ host: HOST, port: redisPort });
        const pending = [];
        let dropTimer;
        const fail = () => {
            upstream.destroy();
            if (!dropTimer) downstream.destroy();
        };
        downstream.on('error', fail);
        upstream.on('error', fail);
        upstream.on('close', fail);
        downstream.on('close', () => {
            clearTimeout(dropTimer);
            downstreams.delete(downstream);
            upstream.destroy();
        });
        downstream.on('data', framed(frame => {
            if (dropTimer) return false;
            pending.push(batchCommand(frame, armKey));
            upstream.write(frame);
        }, fail));
        upstream.on('data', framed(frame => {
            // Push and attribute frames do not consume a request from the pipeline.
            const type = String.fromCharCode(frame[0]);
            const command = type === '>' || type === '|' ? undefined : pending.shift();
            if (command && command.key === armKey && committed(frame, command)) {
                const { screeningId, entryId, reservationId } = command;
                status = { state: 'dropped', screeningId, entryId, reservationId };
                armKey = undefined;
                // A connection close can trigger Lettuce reconnect and replay before the command times out.
                // Keep this connection silent until its configured 2s Redis timeout has elapsed.
                dropTimer = setTimeout(() => downstream.destroy(), dropHoldMs);
                upstream.destroy();
                return false;
            }
            downstream.write(frame);
        }, fail));
    });
    const control = createControl(async (request, response) => {
        if (request.method === 'GET' && request.url === '/status') {
            response.setHeader('Content-Type', 'application/json');
            response.end(JSON.stringify(status));
        } else if (request.method === 'POST' && request.url === '/arm') {
            let key = '';
            for await (const chunk of request) {
                key += chunk.toString('ascii');
                if (key.length > 64) break;
            }
            if (!/^[a-f0-9]{64}$/.test(key)) {
                response.writeHead(400).end();
            } else if (armKey) {
                response.writeHead(409).end();
            } else {
                armKey = key;
                status = { state: 'armed' };
                response.writeHead(204).end();
            }
        } else {
            response.writeHead(404).end();
        }
    });

    const close = async () => {
        for (const socket of downstreams) socket.destroy();
        await Promise.all([proxy, control].filter(server => server.listening)
            .map(server => new Promise(resolve => server.close(resolve))));
    };
    try {
        proxy.listen(proxyPort, HOST);
        control.listen(controlPort, HOST);
        await Promise.all([once(proxy, 'listening'), once(control, 'listening')]);
    } catch (failure) {
        await close();
        throw failure;
    }
    return { proxyPort: proxy.address().port, controlPort: control.address().port, close };
}

if (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url) {
    const proxy = await startProxy();
    console.log(`Redis proxy on ${HOST}:${proxy.proxyPort}, control on ${HOST}:${proxy.controlPort}`);
}
