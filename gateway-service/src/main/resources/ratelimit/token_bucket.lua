-- Token bucket (architecture section 5.4). Runs atomically inside Redis: concurrent calls for the same bucket,
-- from any number of gateway instances, are executed one after another, so the limit cannot be exceeded.
--
-- KEYS[1]  bucket key (a hash with fields t = milli-tokens and ts = time of the last update in ms)
-- ARGV[1]  capacity C (whole tokens, 1..100000)
-- ARGV[2]  replenish tokens R per period (1..100000)
-- ARGV[3]  replenish period P in milliseconds (1000..3600000)
-- ARGV[4]  tokens requested (1..C)
-- ARGV[5]  '' in production (Redis server time is used); a fixed time in ms only in tests
--
-- Returns { allowed (1/0), whole tokens remaining, ms until a request can succeed (0 if allowed),
--           ms until the bucket is full again }
--
-- Fixed point: tokens are integer milli-tokens. Every value stays an integer below 2^53, where Lua doubles are
-- exact: with the bounds above the largest product is C*1000 * P = 10^8 * 3.6*10^6 = 3.6*10^14.

local SCALE = 1000

local capacity = tonumber(ARGV[1])
local replenish = tonumber(ARGV[2])
local period = tonumber(ARGV[3])
local requested = tonumber(ARGV[4])
if not capacity or not replenish or not period or not requested
        or capacity < 1 or capacity > 100000 or capacity % 1 ~= 0
        or replenish < 1 or replenish > 100000 or replenish % 1 ~= 0
        or period < 1000 or period > 3600000 or period % 1 ~= 0
        or requested < 1 or requested > capacity or requested % 1 ~= 0 then
    return redis.error_reply('ERR invalid token bucket arguments')
end

local now
if ARGV[5] ~= nil and ARGV[5] ~= '' then
    now = tonumber(ARGV[5])
    if not now or now < 0 or now % 1 ~= 0 then
        return redis.error_reply('ERR invalid token bucket time')
    end
else
    local time = redis.call('TIME')
    now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
end

local cap = capacity * SCALE
local rate = replenish * SCALE          -- milli-tokens added per period
local need = requested * SCALE
-- Time to refill an empty bucket completely; also bounds how much elapsed time can ever count.
local full_ms = math.ceil(cap * period / rate)

local state = redis.call('HMGET', KEYS[1], 't', 'ts')
local tokens = tonumber(state[1])
local ts = tonumber(state[2])
if not tokens or not ts or tokens < 0 then
    -- New (or expired, or unreadable) bucket: a missing bucket is a full one.
    tokens = cap
    ts = now
end
if tokens > cap then
    -- The capacity was lowered since the last call.
    tokens = cap
end

if now >= ts then
    local elapsed = now - ts
    if elapsed >= full_ms then
        tokens = cap
        ts = now
    else
        local added = math.floor(elapsed * rate / period)
        if tokens + added >= cap then
            tokens = cap
            ts = now
        elseif added > 0 then
            tokens = tokens + added
            -- Advance ts only by the time that produced the added milli-tokens (rounded up, so never more than was
            -- earned). The rest of the elapsed time carries over to the next call: frequent calls cannot lose refill.
            ts = ts + math.ceil(added * period / rate)
        end
    end
elseif ts - now > full_ms then
    -- The clock went back further than a full refill: restart timing from now, keeping the tokens. Refill time
    -- is never counted twice, so this cannot admit more than the bucket allows.
    ts = now
end
-- Otherwise the clock went back a little: no refill until it has caught up with ts (never counted twice).

local allowed = 0
local retry_ms = 0
if tokens >= need then
    tokens = tokens - need
    allowed = 1
else
    -- Exact: at ts + this time the refill covers the missing milli-tokens.
    retry_ms = ts + math.ceil((need - tokens) * period / rate) - now
end
local reset_ms = math.max(0, ts + math.ceil((cap - tokens) * period / rate) - now)

redis.call('HSET', KEYS[1], 't', tokens, 'ts', ts)
-- After full_ms without calls the bucket is full again, which is what a missing key means: let it expire.
redis.call('PEXPIRE', KEYS[1], full_ms + 1000)

return { allowed, math.floor(tokens / SCALE), retry_ms, reset_ms }
