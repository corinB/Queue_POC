if redis.call('EXISTS', KEYS[1]) == 0 then
    redis.call('HSET', KEYS[1], 'total', ARGV[1], 'available', ARGV[1], 'held', 0)
    return 1
end
local stock = redis.call('HMGET', KEYS[1], 'total', 'available', 'held')
if stock[1] == ARGV[1] and stock[2] and stock[3] then
    return 1
end
return 0
