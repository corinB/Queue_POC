export function experimentPlan() {
    const orders = ['ABCD', 'BDAC', 'DCBA'];
    return [2500, 5000].flatMap((users, level) => orders.flatMap((_, index) =>
        [...orders[(index + level) % orders.length]].map(cell => ({users, repeat: index + 1, cell}))));
}

export function distribution(values) {
    if (!values.length) return {min: null, max: null, mean: null, range: null};
    const min = Math.min(...values);
    const max = Math.max(...values);
    return {min, max, mean: values.reduce((sum, value) => sum + value, 0) / values.length, range: max - min};
}

export function factorEffects(runs) {
    const coefficients = {
        'B-A': {B: 1, A: -1}, 'D-C': {D: 1, C: -1}, 'C-A': {C: 1, A: -1}, 'D-B': {D: 1, B: -1},
        'D-C-B+A': {D: 1, C: -1, B: -1, A: 1},
    };
    const repeats = [...new Set(runs.map(run => run.repeat))];
    return Object.fromEntries(Object.entries(coefficients).map(([name, weights]) => {
        const differences = repeats.flatMap(repeat => {
            const terms = Object.entries(weights).map(([cell, weight]) => ({
                weight, run: runs.find(candidate => candidate.repeat === repeat && candidate.cell === cell),
            }));
            if (terms.some(({run}) => !run?.valid || !Number.isFinite(run.value))) return [];
            return [{repeat, difference: terms.reduce((sum, {weight, run}) => sum + weight * run.value, 0)}];
        });
        return [name, {repeats: differences, ...distribution(differences.map(item => item.difference))}];
    }));
}

function window(events, from, until) {
    const inside = events.filter(event => event.timestampMicros >= from && event.timestampMicros < until);
    return {
        admissions: inside.filter(event => event.kind === 'admit').length,
        releases: inside.filter(event => event.kind === 'release').length,
        admittedCountBefore: events.findLast(event => event.timestampMicros < from)?.admittedCount ?? null,
        admittedCountAfter: events.findLast(event => event.timestampMicros < until)?.admittedCount ?? null,
    };
}

export function summarizeBurst(events, fixtures) {
    events = events.map(event => ({...event, timestampMicros: Number(event.timestampMicros)}));
    const fixtureIds = new Set(fixtures.map(fixture => fixture.reservationId));
    const releases = events.filter(event => event.kind === 'release' && fixtureIds.has(event.reservationId));
    const first = releases[0];
    const last = releases.at(-1);
    const admitted = first ? events.filter(event => event.kind === 'admit' && event.sequence > first.sequence) : [];
    const byBatch = new Map();
    const reservationIds = new Set();
    const applicationIds = new Set();
    let duplicates = 0;
    let fifoInversions = 0;
    let highestQueueNumber = 0;
    for (const event of events.filter(event => event.kind === 'admit')) {
        if (reservationIds.has(event.reservationId) || applicationIds.has(event.applicationId)) duplicates++;
        reservationIds.add(event.reservationId);
        applicationIds.add(event.applicationId);
        if (event.queueNumber < highestQueueNumber) fifoInversions++;
        highestQueueNumber = Math.max(highestQueueNumber, event.queueNumber);
    }
    for (const {batchId} of admitted) {
        if (batchId) byBatch.set(batchId, (byBatch.get(batchId) ?? 0) + 1);
    }
    const origin = first?.timestampMicros;
    const delay = index => admitted[index] ? (admitted[index].timestampMicros - origin) / 1000 : null;
    const restored = last && events.find(event => event.sequence > last.sequence && event.kind === 'admit' &&
        event.admittedCount === event.capacity);
    return {
        firstReleaseMicros: origin ?? null,
        fixtureReleases: new Set(releases.map(event => event.reservationId)).size,
        fixtureReleasesRecorded: releases.length,
        releaseSpreadMs: first ? (last.timestampMicros - origin) / 1000 : null,
        firstAdmissionMs: delay(0), fifthAdmissionMs: delay(4), tenthAdmissionMs: delay(9),
        fullAfterFinalFixtureReleaseMs: restored ? (restored.timestampMicros - origin) / 1000 : null,
        before: first ? window(events, origin - 30e6, origin) : null,
        recovery: first ? window(events, origin, origin + 15e6) : null,
        following: first ? window(events, origin + 15e6, origin + 45e6) : null,
        admissionShortfallAfter15Seconds: first ? Math.max(0, 10 - admitted.filter(event =>
            event.timestampMicros < origin + 15e6).length) : null,
        fifoInversions,
        duplicates,
        capacityViolations: events.filter(event => event.admittedCount < 0 || event.admittedCount > event.capacity).length,
        sequenceViolations: events.filter((event, index) => !Number.isSafeInteger(event.timestampMicros) ||
            event.sequence !== index + 1 ||
            (index > 0 && event.timestampMicros < events[index - 1].timestampMicros)).length,
        multiAdmissionBatches: [...byBatch.values()].filter(size => size > 1).length,
    };
}
