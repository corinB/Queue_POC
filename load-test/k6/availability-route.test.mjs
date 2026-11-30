import { deepStrictEqual } from 'node:assert/strict';
import { test } from 'node:test';
import { createAvailabilityRouter } from './schedule.mjs';

const base = 'http://127.0.0.1:18180';

test('direct workload alternates nodes starting at the VU parity', () => {
    const url = base + '/api/v1/queue-entries/entry/poll?sample=1';
    for (const [vu, target, port] of [[1, 'node-a', 18181], [2, 'node-b', 18182], [3, 'node-a', 18181]]) {
        const expected = {url: `http://127.0.0.1:${port}/api/v1/queue-entries/entry/poll?sample=1`, target};
        const select = createAvailabilityRouter(base, true, vu);
        const firstRequest = select(url);
        deepStrictEqual(firstRequest, expected);
        select(base + '/ops/v1/reservations/reservation');
        select(base + '/mock/v1/authentications');
        const alternatePort = port === 18181 ? 18182 : 18181;
        deepStrictEqual(select(url), {url: `http://127.0.0.1:${alternatePort}/api/v1/queue-entries/entry/poll?sample=1`,
            target: target === 'node-a' ? 'node-b' : 'node-a'});
        deepStrictEqual(select(url), expected);
        deepStrictEqual(firstRequest, expected);
    }
});

test('default keeps the base and direct mode preserves operations and PG requests', () => {
    const workloadUrl = base + '/api/v1/reservations/reservation';
    deepStrictEqual(createAvailabilityRouter(base, false, 2)(workloadUrl), {url: workloadUrl, target: 'base'});
    const select = createAvailabilityRouter(base, true, 2);
    for (const url of [base + '/ops/v1/reservations/reservation',
        'http://127.0.0.1:18183/ops/v1/reservations/reservation',
        'http://127.0.0.1:18184/mock/v1/authentications', base + '/mock/v1/authentications']) {
        deepStrictEqual(select(url), {url});
    }
});
