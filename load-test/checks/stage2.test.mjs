import assert from 'node:assert/strict';
import test from 'node:test';
import { experimentPlan, factorEffects, summarizeBurst } from '../stage2/analysis.mjs';

test('each repeat contains every cell and rotates the run order', () => {
    const plan = experimentPlan();
    assert.equal(plan.length, 24);
    for (const users of [2500, 5000]) {
        const blocks = [];
        for (const repeat of [1, 2, 3]) {
            const cells = plan.filter(x => x.users === users && x.repeat === repeat).map(x => x.cell);
            assert.deepEqual([...cells].sort(), ['A', 'B', 'C', 'D']);
            blocks.push(cells.join(''));
        }
        assert.equal(new Set(blocks).size, 3);
    }
});

test('factor effects retain per-repeat spread and omit invalid pairings', () => {
    const effects = factorEffects([
        {repeat: 1, cell: 'A', value: 10, valid: true}, {repeat: 1, cell: 'B', value: 7, valid: true},
        {repeat: 1, cell: 'C', value: 8, valid: true}, {repeat: 1, cell: 'D', value: 4, valid: true},
        {repeat: 2, cell: 'A', value: 20, valid: true}, {repeat: 2, cell: 'B', value: 19, valid: true},
        {repeat: 2, cell: 'C', value: 18, valid: false}, {repeat: 2, cell: 'D', value: 17, valid: true},
    ]);
    assert.deepEqual(effects['B-A'].repeats, [{repeat: 1, difference: -3}, {repeat: 2, difference: -1}]);
    assert.equal(effects['B-A'].mean, -2);
    assert.equal(effects['D-C-B+A'].mean, -1);
    assert.equal(effects['D-C-B+A'].repeats.length, 1);
});

test('burst uses Redis transition time, sequence and fixture release IDs', () => {
    const event = (sequence, timestampMicros, kind, queueNumber, reservationId, batchId = '') =>
        ({sequence, timestampMicros: String(timestampMicros), kind, queueNumber, reservationId, applicationId: reservationId,
            admittedCount: 10, capacity: 10, batchId});
    const result = summarizeBurst([
        event(1, 2000000, 'release', 1, 'fixture'),
        event(2, 2320000, 'admit', 12, 'r12', 'chunk'),
        event(3, 2320000, 'admit', 11, 'r11', 'chunk'),
        event(4, 3000000, 'release', 9, 'other'),
        event(5, 32990000, 'admit', 13, 'r13'),
    ], [{reservationId: 'fixture'}]);
    assert.equal(result.firstAdmissionMs, 320);
    assert.equal(result.fifthAdmissionMs, null);
    assert.equal(result.fixtureReleases, 1);
    assert.equal(result.recovery.admissions, 2);
    assert.equal(result.following.admissions, 1);
    assert.equal(result.fifoInversions, 1);
    assert.equal(result.multiAdmissionBatches, 1);
});
