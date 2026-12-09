local operation, entryId, buyer, token = ARGV[1], ARGV[2], ARGV[3], ARGV[4]
local now = tonumber(ARGV[5])
local entryPrefix = 'ticket:entry:'
local buyerPrefix = 'ticket:buyer:'
local entryKey = entryPrefix .. entryId
local ownerKey = buyerPrefix .. buyer
local screeningId = operation == 'JOIN' and ARGV[6] or redis.call('HGET', entryKey, 'screeningId')

local function result(code)
    return cjson.encode({code = code})
end

if operation ~= 'JOIN' then
    if not screeningId or redis.call('HGET', entryKey, 'buyerId') ~= buyer then
        return result('NOT_FOUND')
    end
    if operation ~= 'FINISH' and redis.call('HGET', entryKey, 'token') ~= token then
        return result('INVALID_TOKEN')
    end
end

local prefix = 'ticket:screening:' .. screeningId
local state = prefix .. ':admission'
local waiting = prefix .. ':waiting'
local expiry = prefix .. ':expiry'
local closesAt = tonumber(redis.call('HGET', state, 'closesAt'))
local opensAt = tonumber(redis.call('HGET', state, 'opensAt'))

local function ownerOf(key)
    return buyerPrefix .. redis.call('HGET', key, 'buyerId')
end

local function clearOwner(key, id)
    if redis.call('GET', key) == id then
        redis.call('DEL', key)
    end
end

local function closeWaiting(id, reason)
    local key = entryPrefix .. id
    if redis.call('HGET', key, 'status') == 'WAITING' then
        redis.call('HSET', key, 'status', 'ENDED', 'reason', reason)
        clearOwner(ownerOf(key), id)
    end
    redis.call('ZREM', waiting, id)
    redis.call('ZREM', expiry, id)
end

local function cleanup()
    local endLimit = now >= closesAt and '+inf' or now
    for _, id in ipairs(redis.call('ZRANGEBYSCORE', expiry, '-inf', endLimit)) do
        local deadline = tonumber(redis.call('HGET', entryPrefix .. id, 'expiresAt'))
        if now >= closesAt or (deadline and deadline <= now) then
            closeWaiting(id, now >= closesAt and 'CLOSED' or 'EXPIRED')
        end
    end
end

local function view(id, code, includeToken, observedAt)
    local key = entryPrefix .. id
    local values = redis.call('HMGET', key, 'screeningId', 'queueNumber', 'status', 'token', 'lastRenewedAt',
        'expiresAt', 'reservationId', 'admittedAt', 'purchaseDeadline', 'reason')
    if not values[1] then return result('UNAVAILABLE') end
    local response = {code = code, entryId = id, screeningId = values[1], queueNumber = values[2],
        status = values[3], observedAt = tostring(observedAt)}
    if includeToken then response.token = values[4] end
    if values[3] == 'WAITING' then
        local rank = redis.call('ZRANK', waiting, id)
        if not rank then return result('UNAVAILABLE') end
        response.position, response.lastRenewedAt, response.expiresAt = rank + 1, values[5], values[6]
    elseif values[3] == 'ADMITTED' then
        response.reservationId, response.admittedAt, response.purchaseDeadline = values[7], values[8], values[9]
    elseif values[3] == 'ENDED' then
        response.reason = values[10]
    end
    return cjson.encode(response)
end

if operation == 'FINISH' then
    if screeningId ~= ARGV[6] then return result('NOT_FOUND') end
    local status = redis.call('HGET', entryKey, 'status')
    if status == 'ENDED' and redis.call('HGET', entryKey, 'reason') == 'PURCHASE_ENDED' then
        return result('OK')
    end
    if not closesAt or status ~= 'ADMITTED' or redis.call('GET', ownerKey) ~= entryId
        or tonumber(redis.call('HGET', state, 'checkoutCount')) < 1 then
        return result('UNAVAILABLE')
    end
    redis.call('HINCRBY', state, 'checkoutCount', -1)
    redis.call('HSET', entryKey, 'status', 'ENDED', 'reason', 'PURCHASE_ENDED')
    clearOwner(ownerKey, entryId)
    redis.call('ZREM', 'ticket:admitted:deadlines', redis.call('HGET', entryKey, 'reservationId'))
    return result('OK')
end

if not closesAt or redis.call('EXISTS', prefix .. ':stock') == 0 then
    return result('UNAVAILABLE')
end
cleanup()

if operation == 'JOIN' then
    local idem = ownerKey .. ':join:' .. ARGV[7]
    if redis.call('EXISTS', idem) == 1 then
        if redis.call('HGET', idem, 'screeningId') ~= screeningId then return result('IDEMPOTENCY_CONFLICT') end
        return view(redis.call('HGET', idem, 'entryId'), 'OK', true, now)
    end
    local active = redis.call('GET', ownerKey)
    if active then
        local activeKey = entryPrefix .. active
        local activeScreen = redis.call('HGET', activeKey, 'screeningId')
        if not activeScreen then return result('UNAVAILABLE') end
        if activeScreen ~= screeningId then
            local otherClose = tonumber(redis.call('HGET', 'ticket:screening:' .. activeScreen .. ':admission', 'closesAt'))
            local activeExpiry = tonumber(redis.call('HGET', activeKey, 'expiresAt'))
            if not otherClose then return result('UNAVAILABLE') end
            if redis.call('HGET', activeKey, 'status') ~= 'WAITING' or
                (activeExpiry > now and otherClose > now) then
                return result('ACTIVE_ENTRY_EXISTS')
            end
            local otherPrefix = 'ticket:screening:' .. activeScreen
            redis.call('HSET', activeKey, 'status', 'ENDED', 'reason', now >= otherClose and 'CLOSED' or 'EXPIRED')
            redis.call('ZREM', otherPrefix .. ':waiting', active)
            redis.call('ZREM', otherPrefix .. ':expiry', active)
            clearOwner(ownerKey, active)
        else
            redis.call('HSET', idem, 'screeningId', screeningId, 'entryId', active)
            return view(active, 'OK', true, now)
        end
    end
    if now < opensAt or now >= closesAt then return result('SCREENING_CLOSED') end
    if redis.call('ZCARD', waiting) >= tonumber(redis.call('HGET', state, 'waitingLimit')) then
        return result('WAITING_LIMIT_REACHED')
    end
    local number = redis.call('HINCRBY', state, 'lastIssuedNumber', 1)
    redis.call('HSET', entryKey, 'screeningId', screeningId, 'buyerId', buyer, 'token', token,
        'queueNumber', number, 'status', 'WAITING', 'lastRenewedAt', ARGV[5], 'expiresAt', ARGV[8])
    redis.call('ZADD', waiting, number, entryId)
    redis.call('ZADD', expiry, ARGV[8], entryId)
    redis.call('SET', ownerKey, entryId)
    redis.call('HSET', idem, 'screeningId', screeningId, 'entryId', entryId)
    return view(entryId, 'CREATED', true, now)
end

local status = redis.call('HGET', entryKey, 'status')
if operation == 'GET' then
    return view(entryId, 'OK', false, now)
end

if operation == 'WITHDRAW' then
    if status == 'ADMITTED' then return view(entryId, 'ABANDON', false, now) end
    if status == 'WAITING' then closeWaiting(entryId, 'WITHDRAWN') end
    return view(entryId, 'OK', false, now)
end

local poll = entryKey .. ':poll:' .. ARGV[6]
local finished = redis.call('HGET', poll, 'result')
if operation == 'HEARTBEAT' then
    local requested = redis.call('HGET', poll, 'requested')
    if requested and requested ~= ARGV[7] then return result('IDEMPOTENCY_CONFLICT') end
    if finished then return finished end
    if not requested and ARGV[8] == '' then return result('INVALID_REQUEST_TIME') end
    if status ~= 'WAITING' then
        local output = view(entryId, 'OK', false, now)
        redis.call('HSET', poll, 'requested', ARGV[7], 'result', output)
        return output
    end
    if requested then return view(entryId, 'HEARTBEAT', false, now) end
    if redis.call('GET', ownerKey) ~= entryId then return result('UNAVAILABLE') end
    -- Keep a newer renewal when requests from different app instances arrive out of order.
    if now >= tonumber(redis.call('HGET', entryKey, 'lastRenewedAt')) then
        redis.call('HSET', entryKey, 'lastRenewedAt', ARGV[5], 'expiresAt', ARGV[8])
        redis.call('ZADD', expiry, ARGV[8], entryId)
    end
    redis.call('HSET', poll, 'requested', ARGV[7])
    local count = tonumber(redis.call('HGET', state, 'checkoutCount'))
    local capacity = tonumber(redis.call('HGET', state, 'capacity'))
    if redis.call('ZRANK', waiting, entryId) == 0 and count < capacity then
        return view(entryId, 'HEARTBEAT', false, now)
    end
    local output = view(entryId, 'OK', false, now)
    redis.call('HSET', poll, 'result', output)
    return output
end

if operation == 'ADMIT' then
    if finished then return finished end
    if not redis.call('HGET', poll, 'requested') then return result('INVALID_REQUEST') end
    local number = redis.call('ZRANK', waiting, entryId)
    local count = tonumber(redis.call('HGET', state, 'checkoutCount'))
    local capacity = tonumber(redis.call('HGET', state, 'capacity'))
    if status == 'WAITING' and redis.call('GET', ownerKey) == entryId
        and number == 0 and now < closesAt and now >= opensAt and count < capacity then
        local reservationKey = 'ticket:admitted:' .. ARGV[7]
        if redis.call('EXISTS', reservationKey) ~= 0 then return result('UNAVAILABLE') end
        redis.call('HINCRBY', state, 'checkoutCount', 1)
        redis.call('HSET', entryKey, 'status', 'ADMITTED', 'reservationId', ARGV[7], 'orderId', ARGV[8],
            'admittedAt', ARGV[5], 'closesAt', tostring(closesAt), 'purchaseDeadline', ARGV[9])
        redis.call('SET', reservationKey, entryId)
        redis.call('ZADD', 'ticket:admitted:deadlines', ARGV[9], ARGV[7])
        redis.call('ZREM', waiting, entryId)
        redis.call('ZREM', expiry, entryId)
    end
    local output = view(entryId, 'OK', false, now)
    redis.call('HSET', poll, 'result', output)
    return output
end

return result('INVALID_REQUEST')
