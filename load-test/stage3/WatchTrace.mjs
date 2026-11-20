import { open, readFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';

const maxBytes = 64 * 1024;
const maxEvents = 240;
const auditTypes = new Set(['client_transport_refusal', 'purchase_cleanup']);
const details = ['phase', 'journey', 'route', 'method', 'destinationPort', 'httpStatus', 'k6ErrorCode',
    'resultCode', 'purchaseOutcome', 'failureStep'];

async function tail(path) {
    const file = await open(path, 'r').catch(error => {
        if (error.code === 'ENOENT') return null;
        throw error;
    });
    if (!file) return null;
    try {
        const { size } = await file.stat();
        const length = Math.min(maxBytes, size);
        const buffer = Buffer.alloc(length);
        const { bytesRead } = await file.read(buffer, 0, length, size - length);
        const lines = buffer.subarray(0, bytesRead).toString('utf8').split('\n');
        if (size > length) lines.shift();
        lines.pop();
        return lines;
    } finally {
        await file.close();
    }
}

function json(line) {
    try { return JSON.parse(line); }
    catch { return null; }
}

function timestamp(value) {
    return typeof value === 'string' && /^\d{4}-\d{2}-\d{2}T[\d:.]+Z$/.test(value) ? value : null;
}

function fromAudit(line) {
    if (!line.startsWith('AUDIT ')) return null;
    const event = json(line.slice(6));
    if (!auditTypes.has(event?.type)) return null;
    const time = timestamp(event.receivedAt) ?? timestamp(event.recordedAt);
    if (!time) return null;
    const message = details.filter(key => {
        const value = event[key];
        return Number.isFinite(value) || (typeof value === 'string' && /^[a-z\d_.:-]{1,64}$/i.test(value));
    }).map(key => key + '=' + event[key]).join(' ');
    return { source: 'k6', type: event.type, time, message };
}

function fromNginx(line) {
    const prefix = /^(\S+).*?\[(\w+)\]\s+(?:\d+#\d+:\s+)?(?:\*\d+\s+)?(.*)$/.exec(line);
    const time = timestamp(prefix?.[1]);
    if (!time) return null;
    const [, , level, description] = prefix;
    const peer = /, upstream: "https?:\/\/([a-z\d.:-]+)(?:[/"?]|$)/i.exec(description)?.[1];
    const message = description.split(/, (?:client|server|request|upstream|host):|["?]/, 1)[0]
        .replace(/https?:\/\/[^\s,]+/g, '[주소 생략]').slice(0, 240);
    return { source: 'nginx', type: level, time, message: message + (peer ? ' · upstream ' + peer : '') };
}

async function readTrace(directory) {
    const [live, audit] = await Promise.all([
        tail(join(directory, 'diagnostics', 'nginx-stderr.log')), tail(join(directory, 'audit.log'))
    ]);
    const historical = live === null ? await tail(join(directory, 'nginx-stable-errors.json')) : null;
    const nginx = live ?? (historical ?? []).map(line => json(line.trim().replace(/,$/, ''))).filter(line => typeof line === 'string');
    const entries = [...nginx.map(fromNginx), ...(audit ?? []).map(fromAudit)].filter(Boolean)
        .sort((a, b) => b.time.localeCompare(a.time)).slice(0, maxEvents);
    return { runId: directory.split(/[\\/]/).at(-1), nginxMode: live !== null ? 'stream' : historical ? 'snapshot' : 'missing', entries };
}

const pagePath = new URL('./WatchTrace.html', import.meta.url);
export function createTraceServer(directory) {
    return createServer(async (request, response) => {
        const send = (status, type, content) => response.writeHead(status, {
            'Content-Type': type, 'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff'
        }).end(content);
        if (request.method !== 'GET' || !/^(127\.0\.0\.1|localhost)(:\d+)?$/.test(request.headers.host ?? '')) {
            send(403, 'text/plain', 'Forbidden');
            return;
        }
        try {
            switch (request.url) {
                case '/': send(200, 'text/html; charset=utf-8', await readFile(pagePath)); break;
                case '/health': send(200, 'text/plain', 'ok'); break;
                case '/api/trace': send(200, 'application/json', JSON.stringify(await readTrace(directory))); break;
                default: send(404, 'text/plain', 'Not found');
            }
        } catch {
            send(500, 'text/plain', 'Could not read trace files');
        }
    });
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    const { values, positionals } = parseArgs({
        options: { port: { type: 'string', default: '13201' } }, allowPositionals: true
    });
    const [runId] = positionals;
    const port = Number(values.port);
    if (positionals.length !== 1 || !/^[a-z\d_-]{1,64}$/i.test(runId ?? '') ||
        !/^\d{1,5}$/.test(values.port) || port < 1 || port > 65535) {
        throw new Error('Usage: node load-test/stage3/WatchTrace.mjs <run-id> [--port 13201]');
    }
    const directory = fileURLToPath(new URL('../.work/stage3/runs/' + runId, import.meta.url));
    const server = createTraceServer(directory);
    server.listen(port, '127.0.0.1', () => console.log('Stage3 trace: http://127.0.0.1:' + port + '/'));
    process.once('SIGINT', () => server.close());
}
