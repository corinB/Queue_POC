local operation, entryId, buyer, token = ARGV[1], ARGV[2], ARGV[3], ARGV[4]
local now = tonumber(ARGV[5])
local entryPrefix = 'ticket:entry:'
local buyerPrefix = 'ticket:buyer:'
local entryKey = entryPrefix .. entryId
local ownerKey = buyerPrefix .. buyer
local screeningId
if operation == 'JOIN' then
    screeningId = ARGV[6]
elseif operation == 'ADMIT_BATCH' then
    screeningId = entryId
else
    screeningId = redis.call('HGET', entryKey, 'screeningId')
end

local function result(code)
    return cjson.encode({code = code})
end

if operation ~= 'JOIN' and operation ~= 'ADMIT_BATCH' then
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
local batchMetrics = operation == 'ADMIT_BATCH' and (#ARGV - 7) % 6 == 1 and ARGV[#ARGV] == '1'
local pollMetrics = batchMetrics or ((operation == 'HEARTBEAT' or operation == 'ADMIT') and ARGV[11] == '1')
local rankLookups = 0

local function queueRank(id)
    rankLookups = rankLookups + 1
    return redis.call('ZRANK', waiting, id)
end

-- The counters describe this invocation. Keep them out of the replay snapshot.
local function observed(output, path)
    if not pollMetrics then return output end
    return output .. '\n' .. rankLookups .. ':' .. path
end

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

local function view(id, code, includeToken, observedAt, knownRank, windowEligible)
    local key = entryPrefix .. id
    local values = redis.call('HMGET', key, 'screeningId', 'queueNumber', 'status', 'token', 'lastRenewedAt',
        'expiresAt', 'reservationId', 'admittedAt', 'purchaseDeadline', 'reason')
    if not values[1] then return result('UNAVAILABLE') end
    local response = {code = code, entryId = id, screeningId = values[1], queueNumber = values[2],
        status = values[3], observedAt = tostring(observedAt)}
    if includeToken then response.token = values[4] end
    if windowEligible then response.windowEligible = true end
    if values[3] == 'WAITING' then
        local rank = knownRank
        if rank == nil then rank = queueRank(id) end
        if not rank then return result('UNAVAILABLE') end
        response.position, response.lastRenewedAt, response.expiresAt = rank + 1, values[5], values[6]
    elseif values[3] == 'ADMITTED' then
        response.reservationId, response.admittedAt, response.purchaseDeadline = values[7], values[8], values[9]
    elseif values[3] == 'ENDED' then
        response.reason = values[10]
    end
    return cjson.encode(response)
end

local function trace(kind, id, reservation, count, capacity, batchId)
    local run = redis.pcall('HGET', 'admission:stage2:trace:active', screeningId)
    if type(run) ~= 'string' then return end
    local events = 'admission:stage2:trace:' .. run .. ':events'
    local previous = redis.pcall('LLEN', events)
    if type(previous) ~= 'number' then return end
    local time = redis.call('TIME')
    redis.pcall('RPUSH', events, cjson.encode({
        sequence = previous + 1, timestampMicros = time[1] .. string.format('%06d', tonumber(time[2])),
        kind = kind, screeningId = screeningId, applicationId = id, reservationId = reservation,
        queueNumber = tonumber(redis.call('HGET', entryPrefix .. id, 'queueNumber')) or 0,
        admittedCount = count, capacity = capacity, runId = run, batchId = batchId
    }))
end

local function admit(id, reservation, order, deadline, capacity, batchId)
    local reservationKey = 'ticket:admitted:' .. reservation
    if redis.call('EXISTS', reservationKey) ~= 0 then return false end
    local count = redis.call('HINCRBY', state, 'checkoutCount', 1)
    redis.call('HSET', entryPrefix .. id, 'status', 'ADMITTED', 'reservationId', reservation, 'orderId', order,
        'admittedAt', ARGV[5], 'closesAt', tostring(closesAt), 'purchaseDeadline', deadline)
    redis.call('SET', reservationKey, id)
    redis.call('ZADD', 'ticket:admitted:deadlines', deadline, reservation)
    redis.call('ZREM', waiting, id)
    redis.call('ZREM', expiry, id)
    trace('admit', id, reservation, count, capacity, batchId)
    return true
end

local function admitBatch()
    local inputs, byEntry, outputs = {}, {}, {}
    local capacity = tonumber(redis.call('HGET', state, 'capacity'))
    local count = tonumber(redis.call('HGET', state, 'checkoutCount'))
    local ready = closesAt and opensAt and capacity and count and redis.call('EXISTS', prefix .. ':stock') ~= 0
    if ready then cleanup() end

    local last = batchMetrics and #ARGV - 1 or #ARGV
    for offset = 8, last, 6 do
        local id, candidateBuyer, candidateToken, request, reservation, order = unpack(ARGV, offset, offset + 5)
        local key = entryPrefix .. id
        local pollKey = key .. ':poll:' .. request
        local candidate = {id = id, key = key, buyer = candidateBuyer, poll = pollKey,
            reservation = reservation, order = order}
        local fields = redis.call('HMGET', key, 'screeningId', 'buyerId', 'token')
        if fields[1] ~= screeningId or fields[2] ~= candidateBuyer then
            candidate.output = result('NOT_FOUND')
        elseif fields[3] ~= candidateToken then
            candidate.output = result('INVALID_TOKEN')
        elseif not ready then
            candidate.output = result('UNAVAILABLE')
        else
            candidate.output = redis.call('HGET', pollKey, 'result')
            if not candidate.output then
                if not redis.call('HGET', pollKey, 'requested') then
                    candidate.output = result('INVALID_REQUEST')
                else
                    if not byEntry[id] then byEntry[id] = {} end
                    table.insert(byEntry[id], candidate)
                end
            end
        end
        table.insert(inputs, candidate)
    end

    while ready and now >= opensAt and now < closesAt and count < capacity do
        local head = redis.call('ZRANGE', waiting, 0, 0)[1]
        local group = byEntry[head]
        if not group then break end
        local first = group[1]
        local fields = redis.call('HMGET', first.key, 'status', 'expiresAt')
        if fields[1] ~= 'WAITING' or tonumber(fields[2]) <= now
            or redis.call('GET', buyerPrefix .. first.buyer) ~= head then break end

        local admitted = false
        for _, candidate in ipairs(group) do
            local cached = redis.call('HGET', candidate.poll, 'result')
            if cached then
                candidate.output = cached
            elseif admit(head, candidate.reservation, candidate.order, ARGV[6], capacity, ARGV[7]) then
                candidate.output = view(head, 'OK', false, now)
                redis.call('HSET', candidate.poll, 'result', candidate.output)
                admitted = true
                count = count + 1
                break
            else
                candidate.output = result('UNAVAILABLE')
            end
        end
        if not admitted then break end
    end

    for _, candidate in ipairs(inputs) do
        if not candidate.output then
            candidate.output = redis.call('HGET', candidate.poll, 'result')
            if not candidate.output then
                candidate.output = view(candidate.id, 'OK', false, now)
                redis.call('HSET', candidate.poll, 'result', candidate.output)
            end
        end
        table.insert(outputs, candidate.output)
    end
    return '[' .. table.concat(outputs, ',') .. ']'
end

if operation == 'ADMIT_BATCH' then
    return observed(admitBatch(), 'batch')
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
    local count = redis.call('HINCRBY', state, 'checkoutCount', -1)
    redis.call('HSET', entryKey, 'status', 'ENDED', 'reason', 'PURCHASE_ENDED')
    clearOwner(ownerKey, entryId)
    local reservation = redis.call('HGET', entryKey, 'reservationId')
    redis.call('ZREM', 'ticket:admitted:deadlines', reservation)
    trace('release', entryId, reservation, count, tonumber(redis.call('HGET', state, 'capacity')), nil)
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
    if finished then return observed(finished, 'replay') end
    if not requested and ARGV[8] == '' then return result('INVALID_REQUEST_TIME') end
    if status ~= 'WAITING' then
        local output = view(entryId, 'OK', false, now)
        redis.call('HSET', poll, 'requested', ARGV[7], 'result', output)
        return observed(output, 'recheck')
    end
    if requested and ARGV[10] ~= '1' then return observed(view(entryId, 'HEARTBEAT', false, now), 'replay') end
    local ownsEntry = redis.call('GET', ownerKey) == entryId
    if not ownsEntry and not requested then return result('UNAVAILABLE') end
    -- Keep a newer renewal when requests from different app instances arrive out of order.
    if not requested and now >= tonumber(redis.call('HGET', entryKey, 'lastRenewedAt')) then
        redis.call('HSET', entryKey, 'lastRenewedAt', ARGV[5], 'expiresAt', ARGV[8])
        redis.call('ZADD', expiry, ARGV[8], entryId)
    end
    if not requested then redis.call('HSET', poll, 'requested', ARGV[7]) end
    local count = tonumber(redis.call('HGET', state, 'checkoutCount'))
    local capacity = tonumber(redis.call('HGET', state, 'capacity'))
    local rank = queueRank(entryId)
    local knownRank
    if ARGV[9] == '1' then knownRank = rank end
    local windowEligible = ARGV[10] == '1' and ownsEntry and rank and rank < capacity - count
    if requested or windowEligible or (rank == 0 and count < capacity) then
        return observed(view(entryId, 'HEARTBEAT', false, now, knownRank, windowEligible),
            requested and 'replay' or 'candidate')
    end
    local output = view(entryId, 'OK', false, now, knownRank)
    redis.call('HSET', poll, 'result', output)
    return observed(output, 'ordinary')
end

if operation == 'ADMIT' then
    if finished then return observed(finished, 'replay') end
    if not redis.call('HGET', poll, 'requested') then return result('INVALID_REQUEST') end
    local number = queueRank(entryId)
    local count = tonumber(redis.call('HGET', state, 'checkoutCount'))
    local capacity = tonumber(redis.call('HGET', state, 'capacity'))
    if status == 'WAITING' and redis.call('GET', ownerKey) == entryId
        and number == 0 and now < closesAt and now >= opensAt and count < capacity then
        if not admit(entryId, ARGV[7], ARGV[8], ARGV[9], capacity, nil) then return result('UNAVAILABLE') end
    end
    local knownRank
    if ARGV[10] == '1' then knownRank = number end
    local output = view(entryId, 'OK', false, now, knownRank)
    redis.call('HSET', poll, 'result', output)
    return observed(output, 'single')
end

return result('INVALID_REQUEST')
