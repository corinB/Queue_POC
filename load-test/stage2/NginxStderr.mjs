import { closeSync, openSync, readFileSync, writeFileSync, writeSync } from 'node:fs';
import http from 'node:http';
import { fileURLToPath } from 'node:url';
import { resolve } from 'node:path';

export function dockerStderr(write) {
    let pending = Buffer.alloc(0);
    return {
        push(chunk) {
            pending = Buffer.concat([pending, chunk]);
            while (pending.length >= 8) {
                const channel = pending[0];
                const length = pending.readUInt32BE(4);
                if (channel !== 1 && channel !== 2) throw new Error('Unexpected Docker log stream channel');
                if (pending.length < 8 + length) return;
                if (channel === 2) write(pending.subarray(8, 8 + length));
                pending = pending.subarray(8 + length);
            }
        },
        end() {
            if (pending.length) throw new Error('Docker log stream ended in a truncated frame');
        },
    };
}

export function refusalTally(content, start, end) {
    const matching = content.split(/\r?\n/).filter(line => {
        const time = Date.parse(line.slice(0, line.indexOf(' ')));
        return time >= start && time < end && /\[error\].*upstream/.test(line);
    });
    return {
        upstreamErrors: matching.length,
        upstreamConnectionRefused: matching.filter(line =>
            /connect\(\) failed.*(Connection refused|actively refused)/i.test(line)).length,
    };
}

function capture(mode, socketPath, output, since) {
    if (!['probe', 'follow'].includes(mode) || !socketPath?.startsWith('\\\\.\\pipe\\') ||
        (mode === 'follow' && !output) || !Number.isInteger(since) || since < 0) {
        throw new Error('Usage: node NginxStderr.mjs follow <local-pipe> <log-file> [since-unix-seconds], or probe <local-pipe> [since-unix-seconds]');
    }
    const state = {mode, since, requestedAt: new Date().toISOString()};
    const fd = mode === 'follow' ? openSync(output, 'ax') : null;
    const statePath = mode === 'follow' ? output + '.coverage.json' : null;
    const saveState = () => {
        if (statePath) writeFileSync(statePath, JSON.stringify(state, null, 2));
    };
    const decode = dockerStderr(chunk => {
        if (fd === null) process.stdout.write(chunk);
        else writeSync(fd, chunk);
    });
    saveState();
    return new Promise((resolveCapture, reject) => {
        const request = http.request({
            socketPath,
            method: 'GET',
            path: '/containers/ticketing-load-nginx-1/logs?stdout=0&stderr=1&timestamps=1&follow=' +
                (mode === 'follow' ? 1 : 0) + '&since=' + since,
        });
        let completed = false;
        function finish(error) {
            if (completed) return;
            completed = true;
            state.closedAt = new Date().toISOString();
            if (error) state.error = error.message;
            if (fd !== null) closeSync(fd);
            saveState();
            if (error) reject(error);
            else resolveCapture();
        }
        function shutdown() {
            finish();
            request.destroy();
        }
        process.once('SIGINT', shutdown);
        process.once('SIGTERM', shutdown);
        request.once('error', finish);
        request.once('response', response => {
            if (response.statusCode !== 200) {
                response.resume();
                finish(new Error('Docker log API returned HTTP ' + response.statusCode));
                return;
            }
            state.openedAt = new Date().toISOString();
            saveState();
            if (mode === 'follow') console.log(JSON.stringify(state));
            response.on('data', chunk => {
                try { decode.push(chunk); }
                catch (error) { finish(error); request.destroy(); }
            });
            response.once('error', finish);
            response.once('end', () => {
                try { decode.end(); finish(); }
                catch (error) { finish(error); }
            });
        });
        request.end();
    });
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    const [mode, input, output, since] = process.argv.slice(2);
    if (mode === 'count') {
        const run = JSON.parse(readFileSync(output, 'utf8').replace(/^\uFEFF/, ''));
        const state = JSON.parse(readFileSync(input + '.coverage.json', 'utf8'));
        if (!run.loadStoppedAt || !(run.stableStartMs < run.stableEndMs)) throw new Error('Completed stable run is required');
        const covered = Date.parse(state.openedAt) <= run.stableStartMs &&
            Date.parse(state.closedAt ?? new Date().toISOString()) >= run.stableEndMs;
        console.log(JSON.stringify({runId: run.runId, covered, ...refusalTally(
            readFileSync(input, 'utf8'), run.stableStartMs, run.stableEndMs,
        )}, null, 2));
    } else {
        await capture(mode, input, mode === 'follow' ? output : null,
            Number((mode === 'follow' ? since : output) ?? Math.floor(Date.now() / 1000)));
    }
}
