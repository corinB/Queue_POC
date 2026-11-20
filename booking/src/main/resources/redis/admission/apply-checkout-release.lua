local workKey, pending, appliedKey, preparationDue = unpack(KEYS)
local entryId, appliedAt = ARGV[1], ARGV[2]

local function keyType(key)
    return redis.call('TYPE', key).ok
end

local function absentOr(key, expected)
    local actual = keyType(key)
    return actual == 'none' or actual == expected
end

local function readObject(key)
    local encoded = redis.call('GET', key)
    if not encoded then return nil end
    local ok, decoded = pcall(cjson.decode, encoded)
    if ok and type(decoded) == 'table' then return decoded end
    return false
end

local function present(value)
    return type(value) == 'string' and string.find(value, '%S') ~= nil
end

local outcomes = {SOLD = true, DECLINED = true, EXPIRED = true, ABANDONED = true}
local function validWork(work)
    return work.eventType == 'CheckoutReleaseReady' and work.schemaVersion == 1
        and present(work.eventId) and work.entryId == entryId and present(work.screeningId)
        and present(work.buyerId) and present(work.reservationId)
        and (work.orderId == nil or present(work.orderId))
        and present(work.occurredAt) and outcomes[work.outcome] == true
end

local function matchesHint(work)
    return ARGV[3] == nil or (work.screeningId == ARGV[3] and work.buyerId == ARGV[4]
        and work.reservationId == ARGV[5] and (ARGV[6] == '' or work.orderId == ARGV[6])
        and work.outcome == ARGV[7])
end

local function matchesApplied(existing, work)
    return validWork(existing) and present(existing.appliedAt) and existing.eventId == work.eventId
        and existing.screeningId == work.screeningId and existing.buyerId == work.buyerId
        and existing.reservationId == work.reservationId and existing.orderId == work.orderId
        and existing.outcome == work.outcome and existing.occurredAt == work.occurredAt
end

if not absentOr(workKey, 'string') or not absentOr(appliedKey, 'string')
    or not absentOr(pending, 'zset') then return 'CONFLICT' end
local work = readObject(workKey)
if work == nil then return 'RETRY' end
if not work or not validWork(work) or not matchesHint(work) then return 'CONFLICT' end

local applied = readObject(appliedKey)
if applied ~= nil then
    if not applied or not matchesApplied(applied, work) then return 'CONFLICT' end
    redis.call('ZREM', pending, entryId)
    return 'ALREADY_RELEASED'
end

local entry = 'booking:entry:' .. entryId
local owner = 'booking:buyer:' .. work.buyerId
local state = 'booking:screening:' .. work.screeningId .. ':admission'
if not absentOr(entry, 'hash') or not absentOr(owner, 'string') or not absentOr(state, 'hash')
    or not absentOr(preparationDue, 'zset') then return 'CONFLICT' end
if not redis.call('ZSCORE', pending, entryId) or keyType(entry) == 'none' then return 'RETRY' end

local screeningId, buyerId, reservationId, status = unpack(redis.call('HMGET', entry, 'screeningId', 'buyerId',
    'reservationId', 'status'))
if screeningId ~= work.screeningId or buyerId ~= work.buyerId then return 'CONFLICT' end
if redis.call('GET', owner) ~= entryId then return 'CONFLICT' end
if status == 'PREPARING' or status == 'PREPARATION_CLOSING' then
    if reservationId and reservationId ~= work.reservationId then return 'CONFLICT' end
    return 'RETRY'
end
if status ~= 'ADMITTED' or reservationId ~= work.reservationId then return 'CONFLICT' end

local count = redis.call('HGET', state, 'checkoutCount')
if not count or not string.match(count, '^[1-9]%d*$') or tonumber(count) > 2147483647 then
    return 'CONFLICT'
end

work.appliedAt = appliedAt
local receipt = cjson.encode(work)
redis.call('HINCRBY', state, 'checkoutCount', -1)
redis.call('HSET', entry, 'status', 'ENDED', 'reason', 'PURCHASE_ENDED')
redis.call('DEL', owner)
redis.call('SET', appliedKey, receipt)
redis.call('ZREM', preparationDue, entryId)
redis.call('ZREM', pending, entryId)
return 'RELEASED'
