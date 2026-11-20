local inbox, state = KEYS[1], KEYS[2]
local screening, opensAt, closesAt, startsAt, total, capacity, waitingLimit = unpack(ARGV)
local original = cjson.encode({screening, opensAt, closesAt, startsAt, total})
local event = redis.call('GET', inbox)
local schedule = redis.call('HGET', state, 'schedule')
if (event and event ~= original) or (schedule and schedule ~= original) then return 'CONFLICT' end
if not schedule then
    redis.call('HSET', state, 'schedule', original, 'opensAt', opensAt, 'closesAt', closesAt,
        'startsAt', startsAt, 'capacity', capacity, 'waitingLimit', waitingLimit,
        'checkoutCount', 0, 'lastIssuedNumber', 0)
end
redis.call('SET', inbox, original)
return 'OK'
