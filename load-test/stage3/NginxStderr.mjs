import { closeSync, existsSync, openSync, renameSync, writeFileSync, writeSync } from 'node:fs';
import { request } from 'node:http';
import { isAbsolute } from 'node:path';
import { dockerStderr } from '../stage2/NginxStderr.mjs';

const [socketPath, containerId, output, sentinel] = process.argv.slice(2);
const localSocket = socketPath && (process.platform === 'win32'
    ? socketPath.startsWith('\\\\.\\pipe\\')
    : isAbsolute(socketPath));
if (!localSocket || !/^[a-f\d]{12,64}$/i.test(containerId ?? '') || !output || !sentinel || output === sentinel) {
    throw new Error('Usage: node NginxStderr.mjs <local-socket> <container-id> <log-file> <stop-file>');
}

const statePath = output + '.coverage.json';
if (existsSync(statePath) || existsSync(sentinel)) throw new Error('Coverage and stop files must be new');
const fd = openSync(output, 'wx');
const state = { containerId, requestedAt: new Date().toISOString() };

function saveState() {
    const temporary = statePath + '.' + process.pid + '.tmp';
    writeFileSync(temporary, JSON.stringify(state, null, 2) + '\n');
    renameSync(temporary, statePath);
}

try {
    saveState();
    const decode = dockerStderr(chunk => writeSync(fd, chunk));
    await new Promise((resolve, reject) => {
        const stream = request({
            socketPath,
            method: 'GET',
            path: '/containers/' + containerId + '/logs?stdout=0&stderr=1&timestamps=1&follow=1&tail=0'
        });
        let finished = false;
        const onSignal = () => stop('signal');
        const stopTimer = setInterval(() => {
            if (existsSync(sentinel)) stop('sentinel');
        }, 50);

        function finish(reason, error) {
            if (finished) return;
            finished = true;
            clearInterval(stopTimer);
            process.removeListener('SIGINT', onSignal);
            process.removeListener('SIGTERM', onSignal);
            stream.destroy();
            state.closedAt = new Date().toISOString();
            state.stoppedBy = reason;
            if (error) state.error = error.message;
            try { saveState(); }
            catch (failure) { reject(failure); return; }
            if (error) reject(error);
            else resolve();
        }

        function stop(reason) {
            if (!state.openedAt) finish('error', new Error('Docker log stream stopped before opening'));
            else finish(reason);
        }

        process.once('SIGINT', onSignal);
        process.once('SIGTERM', onSignal);
        stream.once('error', error => finish('error', error));
        stream.once('response', response => {
            if (response.statusCode !== 200) {
                finish('error', new Error('Docker log API returned HTTP ' + response.statusCode));
                return;
            }
            try {
                state.openedAt = new Date().toISOString();
                saveState();
            } catch (error) {
                finish('error', error);
                return;
            }
            response.on('data', chunk => {
                try { decode.push(chunk); }
                catch (error) { finish('error', error); }
            });
            response.once('error', error => finish('error', error));
            response.once('end', () => {
                try {
                    decode.end();
                    finish('error', new Error('Docker log stream ended before shutdown'));
                } catch (error) {
                    finish('error', error);
                }
            });
        });
        stream.end();
    });
} finally {
    closeSync(fd);
}
