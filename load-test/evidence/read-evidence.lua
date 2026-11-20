local result = { screenings = {}, active = {}, holds = {}, unlinked = {} }
local ids = {}
for _, id in ipairs(cjson.decode(ARGV[1])) do
    ids[id] = true
    local prefix = 'ticket:screening:' .. id
    result.screenings[id] = {
        stock = redis.call('HMGET', prefix .. ':stock', 'total', 'available', 'held', 'version'),
        admission = redis.call('HMGET', prefix .. ':admission', 'capacity', 'checkoutCount', 'lastIssuedNumber', 'waitingLimit'),
        waiting = redis.call('ZCARD', prefix .. ':waiting')
    }
end
for _, reservation in ipairs(redis.call('ZRANGE', 'ticket:admitted:deadlines', 0, -1)) do
    local entry = redis.call('GET', 'ticket:admitted:' .. reservation)
    if entry then
        local fields = redis.call('HMGET', 'ticket:entry:' .. entry, 'screeningId', 'buyerId', 'status', 'reservationId')
        if not fields[1] then
            table.insert(result.unlinked, reservation)
        elseif ids[fields[1]] then
            table.insert(result.active, {
                screeningId = fields[1], buyerId = fields[2], status = fields[3], entryId = entry,
                reservationId = reservation, entryReservationId = fields[4],
                owner = fields[2] and redis.call('GET', 'ticket:buyer:' .. fields[2])
            })
        end
    else
        table.insert(result.unlinked, reservation)
    end
end
for _, id in ipairs(cjson.decode(ARGV[2])) do
    result.holds[id] = redis.call('HMGET', 'ticket:hold:' .. id,
        'screeningId', 'reservationId', 'quantity', 'status', 'restored')
end
return cjson.encode(result)
