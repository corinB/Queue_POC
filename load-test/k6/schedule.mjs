export const QUEUE_CYCLE_MS = 5000;
export const QUEUE_BUCKET_MS = 100;

const minuteMs = 60000;
const periodicWarmupMs = 3 * minuteMs;
const enduranceStableMinutes = 60;

export function planFor(mode, warmup, low, high, periodicSmoke = false) {
    if (mode === 'main') {
        const start = [0, 600000, 1500000, 1800000, 2100000, 2400000, 3300000];
        const names = ['warmup', 'low', 'ramp', 'refund', 'recovery', 'high', 'drain'];
        return {
            windows: names.map((name, index) => ({phase: name, startMs: start[index], endMs: start[index + 1] ?? 3600000})),
            activeMs: 3300000,
            endMs: 3600000,
            normalMs: 3300000,
            phase: (elapsed) => names.find((_, index) => elapsed < (start[index + 1] ?? Infinity)),
            population: (elapsed) => {
                if (elapsed < 1500000) return low;
                if (elapsed < 1800000) return low + Math.floor((high - low) * (elapsed - 1500000) / 300000);
                return elapsed < 3300000 ? high : 0;
            },
        };
    }
    const endurance = mode === 'endurance';
    const periodic = mode === 'periodic' || endurance;
    if (periodic) warmup = periodicSmoke ? 30000 : periodicWarmupMs;
    const stableMs = endurance ? enduranceStableMinutes * minuteMs : periodic ? 24 * minuteMs : 120000;
    const activeMs = mode === 'smoke' ? 45000 : warmup + (periodic && periodicSmoke ? 45000 : stableMs);
    const endMs = activeMs + (mode === 'periodic' && !periodicSmoke ? 180000 : 35000);
    const windows = mode === 'smoke'
        ? [{phase: 'smoke', startMs: 0, endMs: activeMs}]
        : [{phase: 'warmup', startMs: 0, endMs: warmup}, {phase: 'stable', startMs: warmup, endMs: activeMs}];
    windows.push({phase: 'drain', startMs: activeMs, endMs});
    return {
        windows,
        activeMs,
        endMs,
        normalMs: mode === 'smoke' ? 5000 : activeMs,
        phase: (elapsed) => elapsed >= activeMs ? 'drain' : mode === 'smoke' ? 'smoke' : elapsed < warmup ? 'warmup' : 'stable',
        population: (elapsed) => elapsed < activeMs ? low : 0,
    };
}

export function queueSlots(population, shard, shards) {
    const slots = [];
    const buckets = QUEUE_CYCLE_MS / QUEUE_BUCKET_MS;
    for (let id = 0; id < population; id++) {
        const bucket = id % buckets;
        if ((Math.floor(id / buckets) + bucket) % shards !== shard) continue;
        slots.push({
            id,
            screening: id % 10 < 7 ? 'queueA' : 'queueB',
            offset: bucket * QUEUE_BUCKET_MS,
        });
    }
    return slots;
}

function queueSchedule(slots) {
    const buckets = new Map();

    function add(subject, at) {
        const bucket = buckets.get(at) ?? [];
        bucket.push(subject);
        buckets.set(at, bucket);
    }

    for (const subject of slots) add(subject, subject.offset);

    return {
        add,
        take(at) {
            const bucket = buckets.get(at) ?? [];
            buckets.delete(at);
            return bucket;
        },
    };
}

function nextQueueBucket(now) {
    return (Math.floor(now / QUEUE_BUCKET_MS) + 1) * QUEUE_BUCKET_MS;
}

export function createAdaptiveQueueSchedule(slots, random = Math.random) {
    const {add, take} = queueSchedule(slots);
    const farPollMinMs = 8000;
    const farPollMaxMs = 12000;
    const farPollChoices = (farPollMaxMs - farPollMinMs) / QUEUE_BUCKET_MS + 1;
    return {
        take,
        reschedule(subject, at, now, refreshed = true) {
            const confirmedFarPosition = refreshed && subject.status === 'WAITING' &&
                Number.isInteger(subject.position) && subject.position > 100;
            const delay = confirmedFarPosition
                ? farPollMinMs + Math.floor(random() * farPollChoices) * QUEUE_BUCKET_MS
                : QUEUE_CYCLE_MS;
            add(subject, Math.max(at + delay, nextQueueBucket(now)));
        },
    };
}

const requestToleranceMs = 5000;
const pollRequestTimeoutMs = 1500;
export const WAITING_DEADLINE_RESERVE_MS = 2000;

export function serverPollHint(subject, entry, sentAt, now) {
    const fallback = reason => ({delay: QUEUE_CYCLE_MS, reason});
    const observedAt = Date.parse(entry?.observedAt);
    if (entry?.status !== 'WAITING' || entry.entryId !== subject.entryId ||
        !(observedAt >= sentAt - requestToleranceMs && observedAt <= now + requestToleranceMs) ||
        (Number.isFinite(subject.observedAt) && observedAt < subject.observedAt)) return fallback('stale');
    const delay = entry.nextPollAfterMs;
    if (delay === undefined) return fallback('missing');
    if (!Number.isInteger(delay) || delay < 1000 || delay > 10000 || delay % QUEUE_BUCKET_MS !== 0) {
        return fallback('invalid');
    }
    return {delay, reason: 'applied'};
}

export function createServerHintQueueSchedule(slots) {
    const {add, take} = queueSchedule(slots);
    return {
        take,
        reschedule(subject, sentAt, now, delay = QUEUE_CYCLE_MS, expiresAt) {
            const nextBucket = nextQueueBucket(now);
            const requestedBucket = Math.ceil((sentAt + delay) / QUEUE_BUCKET_MS) * QUEUE_BUCKET_MS;
            const latestSafeBucket = Math.floor((expiresAt - WAITING_DEADLINE_RESERVE_MS) /
                QUEUE_BUCKET_MS) * QUEUE_BUCKET_MS;
            const next = !Number.isFinite(latestSafeBucket) ? requestedBucket
                : nextBucket <= latestSafeBucket ? Math.min(requestedBucket, latestSafeBucket)
                : Math.ceil(expiresAt / QUEUE_BUCKET_MS) * QUEUE_BUCKET_MS;
            add(subject, Math.max(nextBucket, next));
        },
    };
}

export function waitingPollRetryAt(status, requestedAt, now, expiresAt, stopAt, retryDelay = 1000) {
    const retryAt = now + retryDelay;
    if ((status === 0 || status >= 500) && retryAt - requestedAt >= 0 &&
        retryAt - requestedAt + pollRequestTimeoutMs <= requestToleranceMs &&
        retryAt + WAITING_DEADLINE_RESERVE_MS <= expiresAt &&
        retryAt < stopAt) return retryAt;
    return null;
}

export async function recoverWaitingPoll(result, req, requestedAt, expiresAt, stopAt, {now, waitUntil, replay, observe}) {
    const retryAt = waitingPollRetryAt(result.status, requestedAt, now(), expiresAt, stopAt);
    if (retryAt !== null) {
        await waitUntil(retryAt);
        if (waitingPollRetryAt(result.status, requestedAt, now(), expiresAt, stopAt, 0) !== null) {
            result = await replay(req);
        }
    }
    if (result.status === 0 || result.status >= 500 || result.data?.code === 'CONCURRENT_UPDATE') return observe();
    return result;
}

export function periodicRefundWaves(smoke, mode = 'periodic') {
    if (!smoke && mode === 'endurance') {
        const waves = Array.from({length:enduranceStableMinutes - 1}, (_, index) => ({
            scheduledAtMs:periodicWarmupMs + (index + 1) * minuteMs,
            size:6,
            kind:'regular',
        }));
        const massWaveMinute = 30;
        waves.splice(massWaveMinute, 0, {
            scheduledAtMs:periodicWarmupMs + massWaveMinute * minuteMs + 10000,
            size:100,
            kind:'mass',
        });
        return waves;
    }
    const interval = smoke ? 15000 : minuteMs;
    const first = smoke ? 30000 : periodicWarmupMs;
    const massWave = smoke ? 1 : 12;
    return Array.from({length:smoke ? 3 : 24}, (_, wave) => ({
        scheduledAtMs:first + wave * interval,
        size:wave === massWave ? (smoke ? 12 : 100) : 6,
        kind:wave === massWave ? 'mass' : 'regular',
    }));
}

export function verifyPeriodicFixtures(fixtures, slots, runId, screeningId, quantity, startMs) {
    if (!Array.isArray(fixtures) || fixtures.length !== slots.length) {
        throw new Error('Expected exactly ' + slots.length + ' pre-issued refund fixtures');
    }
    const byId = new Map();
    const reservations = new Set();
    for (const fixture of fixtures) {
        if (byId.has(fixture?.fixtureId)) throw new Error('Duplicate fixture ' + fixture.fixtureId);
        byId.set(fixture?.fixtureId, fixture);
    }
    return slots.map(slot => {
        const fixture = byId.get(slot.id);
        if (fixture?.outcome !== 'issued' || fixture.runId !== runId || fixture.screeningId !== screeningId ||
            fixture.buyerId !== runId + '-refund_prep-' + slot.id || !fixture.reservationId ||
            fixture.quantity !== quantity || fixture.issuedQuantity !== quantity || fixture.validQuantity !== quantity) {
            throw new Error('Missing or invalid pre-issued fixture ' + slot.id);
        }
        if (reservations.has(fixture.reservationId)) throw new Error('Duplicate fixture reservation ' + fixture.reservationId);
        reservations.add(fixture.reservationId);
        if (!(Date.parse(fixture.cancellationDeadline) > startMs + slot.refundAt)) {
            throw new Error('Cancellation deadline too early for fixture ' + slot.id);
        }
        return fixture;
    });
}

export function refundSlots(mode, shard, shards, periodicSmoke = false) {
    if (mode === 'smoke') return [{id: 0, purchaseAt: 0, refundAt: 25000}];
    if (mode === 'periodic' || mode === 'endurance') {
        const slots = [];
        let id = 0;
        for (const [waveIndex, wave] of periodicRefundWaves(periodicSmoke, mode).entries()) {
            for (let seat = 0; seat < wave.size; seat++, id++) {
                if (id % shards === shard) {
                    slots.push({id, purchaseAt:id * 600, refundAt:wave.scheduledAtMs,
                        wave:waveIndex + 1, kind:wave.kind, waveSize:wave.size});
                }
            }
        }
        return slots;
    }
    const slots = [];
    for (let id = shard; id < 100; id += shards) {
        slots.push({id, purchaseAt: id * 6000, refundAt: 1800000 + id * 100});
    }
    return slots;
}


export function queueDispatchPhase(plan, scheduledAt, dispatchedAt) {
    return {phase: plan.phase(dispatchedAt), scheduled_phase: plan.phase(scheduledAt)};
}

export async function refundDispatches(slots, close, now, waitUntil, submit, skipped) {
    const responses = [];
    for (const slot of slots) {
        while (now() < slot.refundAt) await waitUntil(slot.refundAt);
        if (now() >= close) skipped(slot);
        else responses.push(submit(slot));
    }
    return Promise.all(responses);
}



export function createQueueDispatcher(limit) {
    const pending = new Map();
    let failure;
    return {
        submit(buyer, work) {
            if (failure) throw failure;
            if (pending.has(buyer)) return 'busy';
            if (pending.size >= limit) return 'full';
            const completion = Promise.resolve(work()).then(
                () => pending.delete(buyer),
                error => {
                    failure ??= error;
                    pending.delete(buyer);
                },
            );
            pending.set(buyer, completion);
            return 'sent';
        },
        async idle() {
            await Promise.all(pending.values());
            if (failure) throw failure;
        },
    };
}
export function createAvailabilityRouter(base, direct, vu) {
    const apiPrefix = base + '/api/v1/';
    let nextIsNodeA = vu % 2 === 1;
    return url => {
        if (!url.startsWith(apiPrefix)) return {url};
        if (!direct) return {url, target: 'base'};
        const port = nextIsNodeA ? 18181 : 18182;
        const target = nextIsNodeA ? 'node-a' : 'node-b';
        nextIsNodeA = !nextIsNodeA;
        return {url: `http://127.0.0.1:${port}${url.slice(base.length)}`, target};
    };
}
