local stock = redis.call('HMGET', KEYS[1], 'total', 'available', 'held', 'version')
if not stock[1] then
    return {}
end
local hold = redis.call('HMGET', KEYS[2],
    'screeningId', 'reservationId', 'selectionVersion', 'quantity', 'status', 'heldAt', 'restored', 'version',
    'protectingAttempt')
local protectionReleased = ARGV[1] ~= '' and redis.call('HGET', KEYS[2], 'unprotected:' .. ARGV[1])
return {
    stock[1], stock[2], stock[3], stock[4] or '0',
    hold[1] or '', hold[2] or '', hold[3] or '', hold[4] or '',
    hold[5] or '', hold[6] or '', hold[7] or '', hold[8] or '0', hold[9] or '', protectionReleased or '0'
}
