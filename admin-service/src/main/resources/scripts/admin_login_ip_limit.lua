-- Counts one login request for a client IP in a fixed window, atomically.
--
-- KEYS[1]  counter key: apigw:adminlogin:ip:{normalized address or IPv6 /64 prefix}
-- ARGV[1]  window length in milliseconds
--
-- Returns { request count in the current window, remaining window time in ms }

local key = KEYS[1]
local count = redis.call('INCR', key)
if count == 1 then
    redis.call('PEXPIRE', key, ARGV[1])
end
local ttl = redis.call('PTTL', key)
if ttl < 0 then
    -- Never leave a counter without an expiry.
    redis.call('PEXPIRE', key, ARGV[1])
    ttl = tonumber(ARGV[1])
end
return { count, ttl }
