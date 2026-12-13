local op, id, buyer, token = ARGV[1], ARGV[2], ARGV[3], ARGV[4]
local now, due = tonumber(ARGV[5]), KEYS[1]
local entries, buyers = 'booking:entry:', 'booking:buyer:'
local key, owner = entries .. id, buyers .. buyer
local batch, join = op == 'PREPARE_BATCH', op == 'JOIN'
local workerRead = op == 'WORK' or op == 'REQUEST_CONFIRMATION'
local workerWrite = op == 'CONFIRMED' or op == 'CLOSED' or op == 'RETRY' or op == 'CANCELLATION_HANDED_OFF'
local screening
if batch then screening = id
elseif join then screening = ARGV[6]
else screening = redis.call('HGET', key, 'screeningId') end

local function result(code)
    return cjson.encode({code = code})
end

if not batch and not join then
    if not screening then return result('NOT_FOUND') end
    if not workerRead then
        if redis.call('HGET', key, 'buyerId') ~= buyer then return result('NOT_FOUND') end
        if workerWrite then
            if screening ~= ARGV[6] then return result('NOT_FOUND') end
        elseif redis.call('HGET', key, 'token') ~= token then
            return result('INVALID_TOKEN')
        end
    end
end

local prefix = 'booking:screening:' .. screening
local state, waiting, expiry = prefix .. ':admission', prefix .. ':waiting', prefix .. ':expiry'
local opensAt, closesAt = unpack(redis.call('HMGET', state, 'opensAt', 'closesAt'))
opensAt, closesAt = tonumber(opensAt), tonumber(closesAt)
if not opensAt or not closesAt then
    if join and redis.call('EXISTS', state) == 0 then return result('NOT_FOUND') end
    local missing = result('UNAVAILABLE')
    if not batch then return missing end
    local outputs = {}
    for i = 6, #ARGV, 4 do outputs[#outputs + 1] = missing end
    return '[' .. table.concat(outputs, ',') .. ']'
end

local rankLookups = 0
local function rank(entryId)
    rankLookups = rankLookups + 1
    return redis.call('ZRANK', waiting, entryId)
end

local function observed(output, path)
    return output .. '\n' .. rankLookups .. ':' .. path
end

local function clearOwner(ownerKey, entryId)
    if redis.call('GET', ownerKey) == entryId then redis.call('DEL', ownerKey) end
end

local function endWaiting(entryId, reason)
    local entry = entries .. entryId
    if redis.call('HGET', entry, 'status') == 'WAITING' then
        redis.call('HSET', entry, 'status', 'ENDED', 'reason', reason)
        clearOwner(buyers .. redis.call('HGET', entry, 'buyerId'), entryId)
    end
    redis.call('ZREM', waiting, entryId)
    redis.call('ZREM', expiry, entryId)
end

local function view(entryId, code, includeToken, knownRank, windowEligible)
    local fields = redis.call('HMGET', entries .. entryId, 'screeningId', 'queueNumber', 'status', 'token',
        'lastRenewedAt', 'expiresAt', 'reservationId', 'admittedAt', 'purchaseDeadline', 'reason')
    if not fields[1] then return result('UNAVAILABLE') end
    local response = {code = code, entryId = entryId, screeningId = fields[1], queueNumber = fields[2],
        observedAt = tostring(now), status = fields[3]}
    if includeToken then response.token = fields[4] end
    if windowEligible then response.windowEligible = true end
    if fields[3] == 'WAITING' then
        local position = knownRank
        if position == nil then position = rank(entryId) end
        if not position then return result('UNAVAILABLE') end
        response.position, response.lastRenewedAt, response.expiresAt = position + 1, fields[5], fields[6]
    elseif fields[3] == 'ADMITTED' then
        response.reservationId, response.admittedAt, response.purchaseDeadline = fields[7], fields[8], fields[9]
    elseif fields[3] == 'ENDED' then
        response.reason = fields[10]
    end
    return cjson.encode(response)
end

local function occupied(status)
    return status == 'PREPARING' or status == 'PREPARATION_CLOSING'
end

local function checkoutRoom()
    local count, capacity = unpack(redis.call('HMGET', state, 'checkoutCount', 'capacity'))
    return tonumber(capacity) - tonumber(count)
end

local function holdSeat(entryId)
    redis.call('HINCRBY', state, 'checkoutCount', 1)
    redis.call('HSET', entries .. entryId, 'status', 'PREPARING')
    redis.call('ZREM', waiting, entryId)
    redis.call('ZREM', expiry, entryId)
    redis.call('ZADD', due, now, entryId)
end

local function startClosing(reason)
    redis.call('HSET', key, 'status', 'PREPARATION_CLOSING', 'closeReason', reason)
    redis.call('ZADD', due, now, id)
end

local function workView(status)
    local fields = redis.call('HMGET', key, 'buyerId', 'admittedAt', 'reservationId', 'cancelRequested')
    return cjson.encode({entryId = id, screeningId = screening, buyerId = fields[1], status = status,
        admittedAt = fields[2] or nil, reservationId = fields[3] or nil, cancelRequested = fields[4] == '1'})
end

local status = redis.call('HGET', key, 'status')
if workerRead then
    if status == 'PREPARING' and now >= closesAt then
        startClosing('CLOSED')
        status = 'PREPARATION_CLOSING'
    end
    if op == 'REQUEST_CONFIRMATION' then
        if status ~= 'PREPARING' or now < opensAt then return result('NOT_CONFIRMABLE') end
        redis.call('HSETNX', key, 'admittedAt', ARGV[5])
    elseif not occupied(status) and not (status == 'ADMITTED'
        and redis.call('HGET', key, 'cancelRequested') == '1'
        and redis.call('HGET', key, 'cancellationHandedOff') ~= '1') then
        return result('NO_WORK')
    end
    return workView(status)
end

if workerWrite then
    if op == 'CONFIRMED' then
        local reservation, admittedAt, deadline = ARGV[7], ARGV[8], ARGV[9]
        if redis.call('HGET', key, 'admittedAt') ~= admittedAt then return result('CONFLICT') end
        if status == 'ADMITTED' then
            if redis.call('HGET', key, 'reservationId') ~= reservation
                or redis.call('HGET', key, 'purchaseDeadline') ~= deadline then return result('CONFLICT') end
            return result('OK')
        end
        if not occupied(status) or redis.call('GET', owner) ~= id then return result('CONFLICT') end
        redis.call('HSET', key, 'status', 'ADMITTED', 'reservationId', reservation, 'purchaseDeadline', deadline)
        if redis.call('HGET', key, 'cancelRequested') == '1' then redis.call('ZADD', due, now, id)
        else redis.call('ZREM', due, id) end
        return result('OK')
    end
    if op == 'CLOSED' then
        if status == 'ENDED' and redis.call('HGET', key, 'preparationClosed') == '1' then return result('OK') end
        if not occupied(status) or redis.call('GET', owner) ~= id
            or tonumber(redis.call('HGET', state, 'checkoutCount')) < 1 then return result('CONFLICT') end
        local reason = redis.call('HGET', key, 'closeReason') or 'CLOSED'
        redis.call('HSET', key, 'status', 'ENDED', 'reason', reason, 'preparationClosed', '1')
        redis.call('HINCRBY', state, 'checkoutCount', -1)
        clearOwner(owner, id)
        redis.call('ZREM', due, id)
        return result('OK')
    end
    if op == 'CANCELLATION_HANDED_OFF' then
        if status ~= 'ADMITTED' or redis.call('HGET', key, 'reservationId') ~= ARGV[7]
            or redis.call('HGET', key, 'cancelRequested') ~= '1' then return result('CONFLICT') end
        redis.call('HSET', key, 'cancellationHandedOff', '1')
        redis.call('ZREM', due, id)
        return result('OK')
    end
    if op == 'RETRY' then
        if status == ARGV[7] then redis.call('ZADD', due, 'XX', now, id) end
        return result('OK')
    end
end

local endLimit = now >= closesAt and '+inf' or now
for _, expired in ipairs(redis.call('ZRANGEBYSCORE', expiry, '-inf', endLimit)) do
    endWaiting(expired, now >= closesAt and 'CLOSED' or 'EXPIRED')
end
local open = now >= opensAt and now < closesAt

if join then
    local receipt = 'booking:join:' .. buyer .. ':' .. ARGV[7]
    local original, originalScreening = unpack(redis.call('HMGET', receipt, 'entryId', 'screeningId'))
    if original then
        if originalScreening ~= screening then return result('IDEMPOTENCY_CONFLICT') end
        return view(original, 'OK', true)
    end
    local active = redis.call('GET', owner)
    if active then
        local activeKey = entries .. active
        local activeScreen, activeStatus, activeExpiry = unpack(redis.call('HMGET', activeKey,
            'screeningId', 'status', 'expiresAt'))
        if not activeScreen then return result('UNAVAILABLE') end
        if activeScreen == screening then
            redis.call('HSET', receipt, 'screeningId', screening, 'entryId', active)
            return view(active, 'OK', true)
        end
        local other = 'booking:screening:' .. activeScreen
        local otherClose = tonumber(redis.call('HGET', other .. ':admission', 'closesAt'))
        if not otherClose then return result('UNAVAILABLE') end
        if activeStatus ~= 'WAITING' or (tonumber(activeExpiry) > now and otherClose > now) then
            return result('ACTIVE_ENTRY_EXISTS')
        end
        redis.call('HSET', activeKey, 'status', 'ENDED', 'reason', now >= otherClose and 'CLOSED' or 'EXPIRED')
        redis.call('ZREM', other .. ':waiting', active)
        redis.call('ZREM', other .. ':expiry', active)
        clearOwner(owner, active)
    end
    if not open then return result('SCREENING_CLOSED') end
    local waitingLimit, lastIssuedNumber = unpack(redis.call('HMGET', state, 'waitingLimit', 'lastIssuedNumber'))
    waitingLimit, lastIssuedNumber = tonumber(waitingLimit), tonumber(lastIssuedNumber)
    if not waitingLimit or waitingLimit < 1 or not lastIssuedNumber or lastIssuedNumber < 0 then
        return result('UNAVAILABLE')
    end
    if redis.call('ZCARD', waiting) >= waitingLimit then
        return result('WAITING_LIMIT_REACHED')
    end
    local ticket = 'ticket:screening:' .. screening
    local totalAtOpening = redis.call('GET', ticket .. ':booking-ready')
    if not totalAtOpening then return result('UNAVAILABLE') end
    local total, available, held = unpack(redis.call('HMGET', ticket .. ':stock', 'total', 'available', 'held'))
    if total ~= totalAtOpening or not available or not held then return result('UNAVAILABLE') end
    local number = redis.call('HINCRBY', state, 'lastIssuedNumber', 1)
    redis.call('HSET', key, 'screeningId', screening, 'buyerId', buyer, 'token', token,
        'queueNumber', number, 'status', 'WAITING', 'lastRenewedAt', ARGV[5], 'expiresAt', ARGV[8])
    redis.call('ZADD', waiting, number, id)
    redis.call('ZADD', expiry, ARGV[8], id)
    redis.call('SET', owner, id)
    redis.call('HSET', receipt, 'screeningId', screening, 'entryId', id)
    return view(id, 'CREATED', true)
end

local function pendingPoll(entryId, receipt, current, knownRank)
    if occupied(current) then return view(entryId, 'RECOVER', false) end
    local output = view(entryId, 'OK', false, knownRank)
    redis.call('HSET', receipt, 'result', output)
    return output
end

if batch then
    local inputs, byEntry, outputs = {}, {}, {}
    for i = 6, #ARGV, 4 do
        local entryId, candidateBuyer, candidateToken, request = unpack(ARGV, i, i + 3)
        local entry = entries .. entryId
        local poll = entry .. ':poll:' .. request
        local candidate = {id = entryId, key = entry, buyer = candidateBuyer, poll = poll}
        local fields = redis.call('HMGET', entry, 'screeningId', 'buyerId', 'token', 'status')
        if fields[1] ~= screening or fields[2] ~= candidateBuyer then candidate.output = result('NOT_FOUND')
        elseif fields[3] ~= candidateToken then candidate.output = result('INVALID_TOKEN')
        else
            candidate.output = redis.call('HGET', poll, 'result')
            if not candidate.output and not redis.call('HGET', poll, 'requested') then
                candidate.output = result('INVALID_REQUEST')
            elseif not candidate.output and fields[4] == 'WAITING' and not byEntry[entryId] then
                byEntry[entryId] = candidate
            end
        end
        inputs[#inputs + 1] = candidate
    end
    local room = checkoutRoom()
    while open and room > 0 do
        local head = redis.call('ZRANGE', waiting, 0, 0)[1]
        local candidate = byEntry[head]
        if not candidate then break end
        local fields = redis.call('HMGET', candidate.key, 'status', 'expiresAt')
        if fields[1] ~= 'WAITING' or tonumber(fields[2]) <= now
            or redis.call('GET', buyers .. candidate.buyer) ~= head then break end
        holdSeat(head)
        candidate.output = view(head, 'CLAIMED', false)
        room = room - 1
    end
    for _, candidate in ipairs(inputs) do
        local output = candidate.output or redis.call('HGET', candidate.poll, 'result')
        if not output then
            output = pendingPoll(candidate.id, candidate.poll, redis.call('HGET', candidate.key, 'status'))
        end
        outputs[#outputs + 1] = output
    end
    return observed('[' .. table.concat(outputs, ',') .. ']', 'batch')
end

status = redis.call('HGET', key, 'status')
if op == 'GET' then return view(id, 'OK', false) end
if op == 'WITHDRAW' then
    if status == 'WAITING' then endWaiting(id, 'WITHDRAWN')
    elseif occupied(status) or status == 'ADMITTED' then
        redis.call('HSET', key, 'cancelRequested', '1')
        if status == 'PREPARING' then startClosing('WITHDRAWN') end
        if redis.call('HGET', key, 'cancellationHandedOff') == '1' then return view(id, 'PENDING', false) end
        redis.call('ZADD', due, now, id)
        return view(id, 'RECOVER', false)
    end
    return view(id, 'OK', false)
end

local receipt = key .. ':poll:' .. ARGV[6]
local finished = redis.call('HGET', receipt, 'result')
local requested = redis.call('HGET', receipt, 'requested')
if op == 'HEARTBEAT' then
    if requested and requested ~= ARGV[7] then return result('IDEMPOTENCY_CONFLICT') end
    if finished then return observed(finished, 'replay') end
    if not requested and ARGV[8] == '' then return result('INVALID_REQUEST_TIME') end
    if status ~= 'WAITING' then
        if not requested then redis.call('HSET', receipt, 'requested', ARGV[7]) end
        return observed(pendingPoll(id, receipt, status), 'recheck')
    end
    if redis.call('GET', owner) ~= id then return result('UNAVAILABLE') end
    if not requested and now >= tonumber(redis.call('HGET', key, 'lastRenewedAt')) then
        redis.call('HSET', key, 'lastRenewedAt', ARGV[5], 'expiresAt', ARGV[8])
        redis.call('ZADD', expiry, ARGV[8], id)
    end
    if not requested then redis.call('HSET', receipt, 'requested', ARGV[7]) end
    local position = rank(id)
    local eligible = position and open and position < checkoutRoom()
    if eligible then return observed(view(id, 'HEARTBEAT', false, position, true), 'candidate') end
    return observed(pendingPoll(id, receipt, status, position), 'ordinary')
end

if finished then return observed(finished, 'replay') end
if not requested then return result('INVALID_REQUEST') end
if op == 'PREPARE' then
    local position
    if status == 'WAITING' then
        position = rank(id)
        if position == 0 and open and checkoutRoom() > 0 and redis.call('GET', owner) == id then
            holdSeat(id)
            return observed(view(id, 'CLAIMED', false), 'single')
        end
    end
    return observed(pendingPoll(id, receipt, status, position), 'single')
end
if op == 'FINISH_POLL' then
    local output = view(id, 'OK', false)
    redis.call('HSET', receipt, 'result', output)
    return output
end
return result('INVALID_REQUEST')
