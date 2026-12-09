local existing = redis.call('EXISTS', KEYS[1], KEYS[2])
if existing == 2 then
    local stockTotal = redis.call("HGET", KEYS[1], "total")
    local limits = redis.call("HMGET", KEYS[2], "capacity", "waitingLimit", "opensAt", "closesAt")
    if stockTotal == ARGV[1] and limits[1] == ARGV[2] and limits[2] == ARGV[3]
        and limits[3] == ARGV[4] and limits[4] == ARGV[5] then
        return 1
    end
    return 0
end
if existing ~= 0 then
    return 0
end
redis.call('HSET', KEYS[1], 'total', ARGV[1], 'available', ARGV[1], 'held', 0)
redis.call('HSET', KEYS[2], 'capacity', ARGV[2], 'waitingLimit', ARGV[3],
    'opensAt', ARGV[4], 'closesAt', ARGV[5], 'checkoutCount', 0, 'lastIssuedNumber', 0)
return 1
