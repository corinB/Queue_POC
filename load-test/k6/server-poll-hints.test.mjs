import assert from 'node:assert/strict';
import test from 'node:test';
import * as schedule from './schedule.mjs';

const subject = {id: 0, offset: 200, entryId: 'entry-1', status: 'WAITING', observedAt: 950};
const entry = {entryId: 'entry-1', status: 'WAITING', observedAt: new Date(1000).toISOString()};

test('only a fresh matching WAITING response can provide a dispatch delay', () => {
    assert.equal(typeof schedule.serverPollHint, 'function');
    for (const ms of [1000, 2300, 5000, 10000]) {
        assert.deepEqual(schedule.serverPollHint(subject, {...entry, nextPollAfterMs: ms}, 1000, 1100),
            {delay: ms, reason: 'applied'});
    }
    for (const ms of [500, 1001, 10500, '5000', null]) {
        assert.deepEqual(schedule.serverPollHint(subject, {...entry, nextPollAfterMs: ms}, 1000, 1100),
            {delay: 5000, reason: 'invalid'});
    }
    assert.deepEqual(schedule.serverPollHint(subject, entry, 1000, 1100), {delay: 5000, reason: 'missing'});
    assert.deepEqual(schedule.serverPollHint(subject, {...entry, entryId: 'other', nextPollAfterMs: 1000}, 1000, 1100),
        {delay: 5000, reason: 'stale'});
    assert.deepEqual(schedule.serverPollHint({...subject, observedAt: 1050}, {...entry, nextPollAfterMs: 1000}, 1000, 1100),
        {delay: 5000, reason: 'stale'});
});

test('server schedule anchors next dispatch to send time and leaves two seconds before expiry', () => {
    assert.equal(typeof schedule.createServerHintQueueSchedule, 'function');
    const polling = schedule.createServerHintQueueSchedule([subject]);
    assert.deepEqual(polling.take(200), [subject]);
    polling.reschedule(subject, 243, 460, 1300, 12000);
    assert.deepEqual(polling.take(1500), []);
    assert.deepEqual(polling.take(1600), [subject]);
    polling.reschedule(subject, 1620, 1800, 10000, 5200);
    assert.deepEqual(polling.take(3200), [subject]);
    polling.reschedule(subject, 3200, 3400, 5000, 5200);
    assert.deepEqual(polling.take(5200), [subject]);
});

test('only transport and server errors may replay within the deadline reserve and original tolerance', () => {
    assert.equal(typeof schedule.waitingPollRetryAt, 'function');
    assert.equal(schedule.waitingPollRetryAt(0, 1000, 2000, 5000, 9000), 3000);
    assert.equal(schedule.waitingPollRetryAt(503, 1000, 2000, 5000, 9000), 3000);
    assert.equal(schedule.waitingPollRetryAt(409, 1000, 2000, 5000, 9000), null);
    assert.equal(schedule.waitingPollRetryAt(503, 1000, 2000, 4999, 9000), null);
    assert.equal(schedule.waitingPollRetryAt(503, 1000, 2000, 5000, 3000), null);
    assert.equal(schedule.waitingPollRetryAt(503, 1000, 4600, 20000, 20000), null);
});

test('the same POST is replayed exactly once before reading the current entry', async () => {
    assert.equal(typeof schedule.recoverWaitingPoll, 'function');
    const req = {params:{headers:{'Idempotency-Key':'key-1'}}, body:'{"requestedAt":"original"}'};
    const calls = [];
    let now = 2000;
    const result = await schedule.recoverWaitingPoll({status:503}, req, 1000, 10000, 20000, {
        now: () => now,
        waitUntil: time => {calls.push(['wait', time]); now = time;},
        replay: request => {calls.push(['post', request]); return {status:0};},
        observe: () => {calls.push(['get']); return {status:200, data:entry};},
    });
    assert.deepEqual(calls, [['wait', 3000], ['post', req], ['get']]);
    assert.equal(calls[1][1], req);
    assert.deepEqual(result, {status:200, data:entry});
});
