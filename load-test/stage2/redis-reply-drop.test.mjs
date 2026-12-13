import assert from 'node:assert/strict';
import { once } from 'node:events';
import { createConnection, createServer } from 'node:net';
import test from 'node:test';
import { startProxy } from './redis-reply-drop.mjs';

const key = 'a'.repeat(64);
const resp = (...args) => `*${args.length}\r\n` + args.map(bulk).join('');
const bulk = value => `$${Buffer.byteLength(value)}\r\n${value}\r\n`;
const command = resp('EVALSHA', 'sha', '0', 'ADMIT_BATCH', 'screen', '', '', '100', '200', 'batch',
    'entry', 'buyer', 'token', key, 'reservation', 'order', '1');
const response = bulk(JSON.stringify([{ code: 'OK', status: 'ADMITTED', reservationId: 'reservation' }]) + '\n0:batch');

test('forwards fragmented and pipelined RESP with RESP3 push and loses only the first committed reply', { timeout: 5000 }, async () => {
    const redisSockets = [];
    const server = createServer(socket => redisSockets.push(socket));
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    let proxy;
    const clients = [];
    const connect = async () => {
        const connected = once(server, 'connection');
        const socket = createConnection({ host: '127.0.0.1', port: proxy.proxyPort });
        clients.push(socket);
        const [upstream] = await connected;
        return [socket, upstream];
    };
    try {
        proxy = await startProxy({ redisPort: server.address().port, proxyPort: 0, controlPort: 0, dropHoldMs: 100 });
        const control = `http://127.0.0.1:${proxy.controlPort}`;
        assert.equal((await fetch(control + '/arm', { method: 'POST', body: key })).status, 204);
        const [socket, upstream] = await connect();
        const hello = resp('HELLO', '3');
        const upstreamRead = readExactly(upstream, hello.length + command.length * 2);
        socket.write(hello + command.slice(0, 30));
        socket.write(command.slice(30) + command);
        assert.equal(await upstreamRead, hello + command + command);

        const handshake = '%1\r\n+proto\r\n:3\r\n';
        const push = '>2\r\n+notice\r\n+hello\r\n';
        const rejected = '-NOSCRIPT No matching script\r\n';
        const socketRead = readExactly(socket, handshake.length + push.length + rejected.length);
        let unexpectedBytes = 0;
        const socketClosed = once(socket, 'close');
        upstream.write(handshake.slice(0, 4));
        upstream.write(handshake.slice(4) + push + rejected + response.slice(0, 15));
        assert.equal(await socketRead, handshake + push + rejected);
        socket.on('data', chunk => { unexpectedBytes += chunk.length; });
        assert.equal((await (await fetch(control + '/status')).json()).state, 'armed');

        upstream.write(response.slice(15));
        await socketClosed;
        assert.equal(unexpectedBytes, 0);
        assert.deepEqual(await (await fetch(control + '/status')).json(), {
            state: 'dropped', screeningId: 'screen', entryId: 'entry', reservationId: 'reservation'
        });
        const [retrySocket, retryUpstream] = await connect();
        const retryInput = readExactly(retryUpstream, command.length);
        retrySocket.write(command);
        assert.equal(await retryInput, command);
        const retryOutput = readExactly(retrySocket, response.length);
        retryUpstream.write(response);
        assert.equal(await retryOutput, response);
    } finally {
        for (const socket of [...clients, ...redisSockets]) socket.destroy();
        await proxy?.close();
        server.close();
    }
});

async function readExactly(socket, length) {
    let result = '';
    while (result.length < length) {
        const [buffer] = await once(socket, 'data');
        result += buffer.toString();
    }
    return result;
}
