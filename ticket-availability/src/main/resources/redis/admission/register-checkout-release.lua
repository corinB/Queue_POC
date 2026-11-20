local existing = redis.call('GET', KEYS[1])
if existing then
    if existing == ARGV[1] then
        return 1
    end
    return 0
end

local pendingType = redis.call('TYPE', KEYS[2]).ok
if pendingType ~= 'none' and pendingType ~= 'zset' then
    return redis.error_reply('checkout release pending index must be a sorted set')
end

redis.call('SET', KEYS[1], ARGV[1])
redis.call('ZADD', KEYS[2], ARGV[2], ARGV[3])
return 1
