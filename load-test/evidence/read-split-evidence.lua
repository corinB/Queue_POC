local result = { screenings = {}, entries = {}, owners = {}, holds = {} }
local pending = "booking:checkout-release:pending"
local function readObject(key)
    local value = redis.call("GET", key)
    if not value then return false end
    local ok, decoded = pcall(cjson.decode, value)
    return ok and type(decoded) == "table" and decoded or "invalid JSON object"
end
local function entry(id)
    if result.entries[id] then return end
    local fields = redis.call("HMGET", "booking:entry:" .. id, "screeningId", "buyerId", "status", "reservationId", "reason")
    result.entries[id] = {
        screeningId = fields[1], buyerId = fields[2], status = fields[3], reservationId = fields[4], reason = fields[5],
        owner = fields[2] and redis.call("GET", "booking:buyer:" .. fields[2]) or false,
        due = redis.call("ZSCORE", "booking:preparation:due", id), pendingScore = redis.call("ZSCORE", pending, id),
        work = readObject("booking:checkout-release:work:" .. id), applied = readObject("booking:checkout-release:applied:" .. id)
    }
end
for _, id in ipairs(cjson.decode(ARGV[1])) do
    local stock = "ticket:screening:" .. id .. ":stock"
    local booking = "booking:screening:" .. id
    result.screenings[id] = {
        stock = redis.call("HMGET", stock, "total", "available", "held", "version"),
        admission = redis.call("HMGET", booking .. ":admission", "capacity", "checkoutCount", "lastIssuedNumber", "waitingLimit"),
        waiting = redis.call("ZCARD", booking .. ":waiting")
    }
end
for _, id in ipairs(cjson.decode(ARGV[2])) do entry(id) end
for _, buyer in ipairs(cjson.decode(ARGV[3])) do
    local id = redis.call("GET", "booking:buyer:" .. buyer)
    if id then
        result.owners[buyer] = id
        entry(id)
    end
end
for _, id in ipairs(cjson.decode(ARGV[4])) do
    result.holds[id] = redis.call("HMGET", "ticket:hold:" .. id, "screeningId", "reservationId", "quantity", "status", "restored")
end
return cjson.encode(result)
