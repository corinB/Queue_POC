import assert from 'node:assert/strict';
import test from 'node:test';
import { planFor, queueSlots, refundSlots, refundDispatches, queueDispatchPhase, createQueueDispatcher } from './schedule.mjs';
import * as schedule from './schedule.mjs';

test('main windows close exactly at the specified boundaries', () => {
  const plan = planFor('main', 0, 5000, 10000);
  for (const [ms, phase] of [[0,'warmup'], [600000,'low'], [1500000,'ramp'], [1800000,'refund'],
      [2100000,'recovery'], [2400000,'high'], [3300000,'drain']]) {
    assert.equal(plan.phase(ms), phase);
  }
  assert.equal(plan.activeMs, 3300000);
  assert.equal(plan.endMs, 3600000);
  assert.equal(plan.population(1650000), 7500);
  assert.equal(plan.population(3300000), 0);
});

test('pilot measures exactly 120 seconds and reserves time for settlement', () => {
  const plan = planFor('pilot', 45000, 1000, 1000);
  assert.equal(plan.phase(44999), 'warmup');
  assert.equal(plan.phase(45000), 'stable');
  assert.equal(plan.phase(164999), 'stable');
  assert.equal(plan.phase(165000), 'drain');
  assert.equal(plan.endMs, 200000);
});

test('one five-second round has one slot per user and a 7:3 split', () => {
  const slots = Array.from({length: 8}, (_, index) => queueSlots(1000, index, 8)).flat();
  assert.equal(slots.length, 1000);
  assert.equal(new Set(slots.map(slot => slot.id)).size, 1000);
  assert.equal(slots.filter(slot => slot.screening === 'queueA').length, 700);
  assert.equal(slots.filter(slot => slot.screening === 'queueB').length, 300);
  assert.deepEqual([...new Set(slots.map(slot => slot.offset))].sort((a,b) => a-b),
    Array.from({length: 50}, (_, index) => index * 100));
});

test('100 buyers have unique purchase and refund slots within the prescribed windows', () => {
  const slots = Array.from({length:10}, (_, index) => refundSlots('main', index, 10)).flat();
  assert.equal(slots.length, 100);
  assert.equal(new Set(slots.map(slot => slot.id)).size, 100);
  assert.equal(Math.min(...slots.map(slot => slot.purchaseAt)), 0);
  assert.equal(Math.max(...slots.map(slot => slot.purchaseAt)), 594000);
  assert.equal(Math.min(...slots.map(slot => slot.refundAt)), 1800000);
  assert.equal(Math.max(...slots.map(slot => slot.refundAt)), 1809900);
});

test('periodic workload holds a constant population through the 27-minute intake', () => {
  const plan = planFor('periodic', 0, 5000, 5000);
  assert.equal(plan.phase(179999), 'warmup');
  assert.equal(plan.phase(180000), 'stable');
  assert.equal(plan.phase(1619999), 'stable');
  assert.equal(plan.phase(1620000), 'drain');
  assert.equal(plan.population(1619999), 5000);
  assert.equal(plan.population(1620000), 0);
  assert.equal(plan.normalMs, 1620000);
  assert.equal(plan.endMs, 1800000);
});

test('periodic refund preparation supplies 23 small waves and one replacement mass wave', () => {
  const byWorker = Array.from({length:12}, (_, worker) => refundSlots('periodic', worker, 12));
  const slots = byWorker.flat().sort((a, b) => a.id - b.id);
  assert.equal(slots.length, 238);
  assert.equal(new Set(slots.map(slot => slot.id)).size, 238);
  assert.equal(slots[0].purchaseAt, 0);
  assert.equal(slots[237].purchaseAt, 142200);
  assert.equal(new Set(slots.map(slot => slot.purchaseAt)).size, 238);
  const waveSizes = new Map();
  for (const {refundAt} of slots) waveSizes.set(refundAt, (waveSizes.get(refundAt) ?? 0) + 1);
  assert.deepEqual([...waveSizes], Array.from({length:24}, (_, wave) =>
    [180000 + wave * 60000, wave === 12 ? 100 : 6]));
  assert.ok(byWorker.every(worker => worker.filter(slot => slot.refundAt === 900000).length >= 8));
});

test('endurance warms all 10,000 users before 60 continuous minutes of queue and purchases', () => {
  const plan = planFor('endurance', 180000, 10000, 10000);
  assert.deepEqual(plan.windows, [
    {phase:'warmup', startMs:0, endMs:180000},
    {phase:'stable', startMs:180000, endMs:3780000},
    {phase:'drain', startMs:3780000, endMs:3815000},
  ]);
  for (const [offset, phase] of [[0, 'warmup'], [179999, 'warmup'], [180000, 'stable'],
      [1980000, 'stable'], [3779999, 'stable']]) {
    assert.equal(plan.phase(offset), phase);
    assert.equal(plan.population(offset), 10000);
  }
  assert.equal(plan.phase(3780000), 'drain');
  assert.equal(plan.population(3780000), 0);
  assert.equal(plan.activeMs, 3780000);
  assert.equal(plan.normalMs, 3780000);
  assert.equal(plan.endMs, 3815000);
});

test('endurance gives every regular refund wave six fixtures and adds a distinct 100-refund wave', () => {
  const waves = schedule.periodicRefundWaves(false, 'endurance');
  assert.deepEqual(waves.filter(wave => wave.kind === 'regular'),
    Array.from({length:59}, (_, index) => ({kind:'regular', size:6, scheduledAtMs:240000 + index * 60000})));
  assert.deepEqual(waves.filter(wave => wave.kind === 'mass'), [
    {kind:'mass', size:100, scheduledAtMs:1990000},
  ]);
  assert.deepEqual(waves.slice(29, 32).map(wave => wave.scheduledAtMs), [1980000, 1990000, 2040000]);
  const slots = Array.from({length:12}, (_, worker) => refundSlots('endurance', worker, 12)).flat();
  assert.equal(slots.length, 454);
  assert.equal(new Set(slots.map(slot => slot.id)).size, 454);
  assert.equal(slots.filter(slot => slot.refundAt === 1990000 && slot.kind === 'mass').length, 100);
});

test('endurance smoke keeps the periodic smoke phase and wave boundaries', () => {
  const plan = planFor('endurance', 180000, 10, 10, true);
  assert.deepEqual(plan.windows, [
    {phase:'warmup', startMs:0, endMs:30000},
    {phase:'stable', startMs:30000, endMs:75000},
    {phase:'drain', startMs:75000, endMs:110000},
  ]);
  assert.deepEqual(schedule.periodicRefundWaves(true, 'endurance'), [
    {kind:'regular', size:6, scheduledAtMs:30000},
    {kind:'mass', size:12, scheduledAtMs:45000},
    {kind:'regular', size:6, scheduledAtMs:60000},
  ]);
});

test('pre-issued refund fixtures must cover each slot, match the run, and remain eligible at dispatch', () => {
  assert.equal(typeof schedule.verifyPeriodicFixtures, 'function');
  const startedAt = Date.parse('2026-12-10T00:00:00Z');
  const slots = [{id:0, refundAt:30000}, {id:1, refundAt:45000}];
  const fixtures = [1, 0].map(id => ({
    fixtureId:id, outcome:'issued', runId:'sample', buyerId:'sample-refund_prep-' + id, screeningId:'refund-screen',
    reservationId:'reservation-' + id, quantity:19, issuedQuantity:19, validQuantity:19,
    cancellationDeadline:'2026-12-10T00:01:00Z',
  }));
  const verify = rows => schedule.verifyPeriodicFixtures(rows, slots, 'sample', 'refund-screen', 19, startedAt);
  assert.deepEqual(verify(fixtures).map(fixture => fixture.fixtureId), [0, 1]);
  assert.throws(() => verify([fixtures[0], fixtures[0]]), /fixture 1/i);
  assert.throws(() => verify([{...fixtures[0], reservationId:fixtures[1].reservationId}, fixtures[1]]), /reservation/i);
  assert.throws(() => verify([{...fixtures[0], runId:'other'}, fixtures[1]]), /fixture 1/i);
  assert.throws(() => verify([{...fixtures[0], cancellationDeadline:'2026-12-10T00:00:44Z'}, fixtures[1]]), /deadline/i);
});



test('a slow refund response cannot prevent the next eligible request reaching its slot', async () => {
  let now = 1800000;
  let releaseFirst;
  const firstResponse = new Promise(resolve => { releaseFirst = resolve; });
  const sent = [];
  const records = await refundDispatches(
    [{refundAt:1809000, id:0}, {refundAt:1809900, id:1}], 1810000,
    () => now,
    target => { now = target; },
    slot => {
      sent.push([slot.id, now]);
      if (slot.id === 0) return firstResponse;
      releaseFirst('first accepted');
      return 'second accepted';
    },
    () => assert.fail('both refund slots are inside the intake window'),
  );
  assert.deepEqual(sent, [[0,1809000],[1,1809900]]);
  assert.deepEqual(records, ['first accepted', 'second accepted']);
});

test('refund dispatch skips a request if its slot wakes after the ten-second window', async () => {
  let now = 1800000;
  const skipped = [];
  const records = await refundDispatches([{refundAt:1809900, id:0}], 1810000,
    () => now, () => { now = 1810000; },
    () => assert.fail('a request must not start after the refund window'), slot => skipped.push(slot.id));
  assert.deepEqual(records, []);
  assert.deepEqual(skipped, [0]);
});

test('refund dispatch waits again if the timer wakes before the scheduled millisecond', async () => {
  let now = 0;
  let wakeups = 0;
  const records = await refundDispatches([{refundAt:100}], 200, () => now,
    target => { now = target - (wakeups++ === 0 ? 1 : 0); },
    () => now, () => assert.fail('the refund window is open'));
  assert.deepEqual(records, [100]);
});

test('a poll due in stable but emitted after intake closes is excluded from stable-to-stable dispatch', () => {
  const plan = planFor('pilot', 30000, 1000, 1000);
  assert.deepEqual(queueDispatchPhase(plan, 29900, 30100), {phase:'stable', scheduled_phase:'warmup'});
  assert.deepEqual(queueDispatchPhase(plan, 149900, 149999), {phase:'stable', scheduled_phase:'stable'});
  assert.deepEqual(queueDispatchPhase(plan, 149900, 150000), {phase:'drain', scheduled_phase:'stable'});
});


test('every 100ms bucket distributes requests evenly across queue shards', () => {
  const loads = Array.from({length:4}, (_, shard) => queueSlots(1000, shard, 4));
  for (let at = 0; at < 5000; at += 100) {
    assert.deepEqual(loads.map(slots => slots.filter(slot => slot.offset === at).length), [5,5,5,5]);
  }
});

test('a pending queue request blocks only the same buyer or a full shard', async () => {
  const dispatcher = createQueueDispatcher(2);
  let releaseSlow;
  const slow = new Promise(resolve => { releaseSlow = resolve; });
  const sent = [];
  const work = (id, result) => () => { sent.push(id); return result; };
  assert.equal(dispatcher.submit(0, work(0, slow)), 'sent');
  assert.equal(dispatcher.submit(0, work(0)), 'busy');
  assert.equal(dispatcher.submit(1, work(1)), 'sent');
  assert.equal(dispatcher.submit(2, work(2)), 'full');
  await Promise.resolve();
  await Promise.resolve();
  assert.equal(dispatcher.submit(2, work(2)), 'sent');
  assert.deepEqual(sent, [0,1,2]);
  releaseSlow();
  await dispatcher.idle();
  assert.equal(dispatcher.submit(0, work(0)), 'sent');
  await dispatcher.idle();
});
