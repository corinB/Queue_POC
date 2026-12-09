if redis.call('HEXISTS', KEYS[1], 'total') == 0
    or (redis.call('HGET', KEYS[1], 'version') or '0') ~= ARGV[1]
    or (redis.call('HGET', KEYS[2], 'version') or '0') ~= ARGV[2] then
    return 0
end

local status = ARGV[9]
local heldAt = redis.call('HGET', KEYS[2], 'heldAt') or ''
if ARGV[11] ~= '' then
    local time = redis.call('TIME')
    local now = tonumber(time[1]) * 1000000 + tonumber(time[2])
    if now >= tonumber(ARGV[11]) then
        status = 'EXPIRED'
    elseif status == 'HELD' then
        heldAt = string.format('%.0f', now)
    end
end

if status ~= 'EXPIRED' then
    redis.call('HSET', KEYS[1], 'available', ARGV[3], 'held', ARGV[4])
end
redis.call('HINCRBY', KEYS[1], 'version', 1)
redis.call('HSET', KEYS[2], 'screeningId', ARGV[5], 'reservationId', ARGV[6],
    'selectionVersion', ARGV[7], 'quantity', ARGV[8], 'status', status,
    'heldAt', heldAt, 'restored', ARGV[10])
if ARGV[13] == 'protect' then
    redis.call('HSET', KEYS[2], 'protectingAttempt', ARGV[12])
elseif ARGV[13] == 'unprotect' then
    redis.call('HDEL', KEYS[2], 'protectingAttempt')
    redis.call('HSET', KEYS[2], 'unprotected:' .. ARGV[12], 1)
end
redis.call('HINCRBY', KEYS[2], 'version', 1)
return 1
