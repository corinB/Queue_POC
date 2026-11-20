export function assessPilot({ planned, sent, responses, serverErrors, payments }, users,
    adaptivePolling = false, serverPollHints = false) {
    const expectedPolls = users * 24;
    const failures = [];
    const dynamicPolling = adaptivePolling || serverPollHints;
    const expectedPollsRange = serverPollHints ? {min: users * 11, max: users * 120}
        : {min: users * 10, max: expectedPolls};
    const validPlanned = dynamicPolling
        ? Number.isInteger(planned) && planned >= expectedPollsRange.min && planned <= expectedPollsRange.max
        : planned === expectedPolls;
    const dispatchTarget = dynamicPolling ? planned : expectedPolls;
    if (!validPlanned) failures.push('planned');
    if (sent < dispatchTarget * 0.95) failures.push('sent');
    if (responses <= 0 || serverErrors > responses * 0.01) failures.push('server-errors');
    if (payments < 324 || payments > 396) failures.push('payments');
    const expectation = serverPollHints ? {serverPollHints: true, expectedPollsRange}
        : adaptivePolling ? {adaptivePolling: true, expectedPollsRange} : {expectedPolls};
    return { ...expectation, planned, sent, responses, serverErrors, payments, failures, passed: failures.length === 0 };
}

export function selectLevels(passed) {
    if (passed.includes(5000) && passed.includes(10000)) return [5000, 10000];
    return passed.length >= 2 ? [...passed].sort((a, b) => a - b).slice(-2) : [];
}
