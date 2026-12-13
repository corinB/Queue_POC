import assert from 'node:assert/strict';
import test from 'node:test';
import { dockerStderr, refusalTally } from '../stage2/NginxStderr.mjs';

function frame(channel, message) {
    const body = Buffer.from(message);
    const header = Buffer.alloc(8);
    header[0] = channel;
    header.writeUInt32BE(body.length, 4);
    return Buffer.concat([header, body]);
}

test('Docker framing survives split headers and payloads and selects stderr', () => {
    const wire = Buffer.concat([frame(1, 'access\n'), frame(2, 'first\n'), frame(2, 'second\n')]);
    const result = [];
    const decode = dockerStderr(chunk => result.push(chunk));
    for (const byte of wire) decode.push(Buffer.from([byte]));
    decode.end();
    assert.equal(Buffer.concat(result).toString(), 'first\nsecond\n');
    assert.throws(() => { decode.push(wire.subarray(0, 3)); decode.end(); }, /truncated/);
});

test('refusals are counted in the half-open stable window', () => {
    const denied = '[error] connect() failed (111: Connection refused) while connecting to upstream';
    const tally = refusalTally([
        '2026-12-09T21:04:59.999999Z ' + denied,
        '2026-12-09T21:05:00.000000Z ' + denied,
        '2026-12-09T21:05:30.000000Z [error] connect() timed out while connecting to upstream',
        '2026-12-09T21:07:00.000000Z ' + denied,
    ].join('\n'), Date.parse('2026-12-09T21:05Z'), Date.parse('2026-12-09T21:07Z'));
    assert.deepEqual(tally, {upstreamErrors: 2, upstreamConnectionRefused: 1});
});
