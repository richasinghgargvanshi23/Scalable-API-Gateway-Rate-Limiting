-- Reserves one admin login attempt for a username, atomically, BEFORE the password is checked.
-- Redis runs the whole script without interleaving other commands, so however many logins arrive at once, at
-- most max_attempts reservations are granted per counter lifetime, and therefore at most max_attempts password
-- checks happen. A reservation is kept as a counted failure unless the login succeeds, in which case the
-- application deletes the key.
--
-- KEYS[1]  counter key: apigw:adminlogin:{normalizedUsername}
-- ARGV[1]  maximum attempts (the lockout threshold)
-- ARGV[2]  failure window in milliseconds (how long attempts are remembered)
-- ARGV[3]  lockout duration in milliseconds (counted from the reservation that reaches the threshold)
--
-- Returns { attempt number, remaining time-to-live in ms, status }
--   status 0 = RESERVED       attempt granted, still below the threshold
--   status 1 = RESERVED_LAST  last attempt granted; the lockout starts now (cleared if this login succeeds)
--   status 2 = LOCKED         no attempt granted: nothing incremented, expiry not extended

local key = KEYS[1]
local max_attempts = tonumber(ARGV[1])

local count = tonumber(redis.call('GET', key) or '0')
if count >= max_attempts then
    return { count, redis.call('PTTL', key), 2 }
end

count = redis.call('INCR', key)
if count == 1 then
    redis.call('PEXPIRE', key, ARGV[2])
end
if count == max_attempts then
    redis.call('PEXPIRE', key, ARGV[3])
    return { count, redis.call('PTTL', key), 1 }
end
return { count, redis.call('PTTL', key), 0 }
