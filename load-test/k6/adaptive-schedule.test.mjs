import assert from 'node:assert/strict';
import test from 'node:test';
import * as schedule from './schedule.mjs';

function createSchedule(slots, random) {
  assert.equal(typeof schedule.createAdaptiveQueueSchedule, 'function');
  return schedule.createAdaptiveQueueSchedule(slots, random);
}

test('takes each initial 100 ms bucket once at its exact offset', () => {
  const slots = [{id: 0, offset: 100}, {id: 1, offset: 200}, {id: 2, offset: 100}];
  const polling = createSchedule(slots);
  assert.deepEqual(polling.take(99), []);
  assert.deepEqual(polling.take(100), [slots[0], slots[2]]);
  assert.deepEqual(polling.take(100), []);
  assert.deepEqual(polling.take(200), [slots[1]]);
});

for (const [random, nextAt] of [[0, 8200], [0.5, 10200], [0.9999, 12200]]) {
  test(`a confirmed waiting position of 101 polls at ${nextAt} ms with random ${random}`, () => {
    const subject = {id: 0, offset: 200, status: 'WAITING', position: 101};
    const polling = createSchedule([subject], () => random);
    polling.reschedule(polling.take(200)[0], 200, 350);
    assert.deepEqual(polling.take(5200), []);
    assert.deepEqual(polling.take(nextAt), [subject]);
    assert.deepEqual(polling.take(nextAt), []);
  });
}

for (const [name, status, position, refreshed] of [
  ['a waiting position of 100', 'WAITING', 100, true],
  ['a missing waiting position', 'WAITING', undefined, true],
  ['a fractional waiting position', 'WAITING', 101.5, true],
  ['a string waiting position', 'WAITING', '101', true],
  ['a preparing buyer', 'PREPARING', 101, true],
  ['an unconfirmed refresh with a stale far position', 'WAITING', 101, false],
]) {
  test(`${name} polls again after 5 seconds`, () => {
    const subject = {id: 0, offset: 200, status, position};
    const polling = createSchedule([subject], () => 0.5);
    polling.reschedule(polling.take(200)[0], 200, 350, refreshed);
    assert.deepEqual(polling.take(5200), [subject]);
    assert.deepEqual(polling.take(10200), []);
  });
}

for (const [now, nextAt] of [[5101, 5200], [5200, 5300]]) {
  test(`completion at ${now} ms reschedules the poll for the next bucket at ${nextAt} ms`, () => {
    const subject = {id: 0, offset: 0};
    const polling = createSchedule([subject]);
    polling.reschedule(polling.take(0)[0], 0, now);
    assert.deepEqual(polling.take(5000), []);
    assert.deepEqual(polling.take(nextAt), [subject]);
  });
}
