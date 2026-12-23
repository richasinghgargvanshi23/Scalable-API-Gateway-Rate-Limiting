package com.richasingh.apigateway.gateway.ratelimit;

/**
 * Reference model of {@code token_bucket.lua} in plain Java {@code long} arithmetic, written from the algorithm's
 * definition (architecture section 5.4). {@code TokenBucketScriptIT} runs random request sequences through both and
 * requires identical answers at every step, which catches arithmetic or conversion errors in the Lua code (Lua
 * doubles, Redis number formatting) that hand-picked examples might miss.
 */
final class TokenBucketModel {

    private static final long SCALE = 1_000;

    private final long cap;
    private final long rate;
    private final long period;
    private final long fullMs;
    private Long tokens;
    private long ts;

    TokenBucketModel(int capacity, int replenishTokens, long periodMs) {
        this.cap = capacity * SCALE;
        this.rate = replenishTokens * SCALE;
        this.period = periodMs;
        this.fullMs = ceilDiv(cap * period, rate);
    }

    /** @return {allowed (1/0), remaining whole tokens, retry ms, reset ms}, as the script returns them */
    long[] consume(long now) {
        if (tokens == null) {
            tokens = cap;
            ts = now;
        }
        long current = Math.min(tokens, cap);
        if (now >= ts) {
            long elapsed = now - ts;
            if (elapsed >= fullMs) {
                current = cap;
                ts = now;
            } else {
                long added = Math.floorDiv(elapsed * rate, period);
                if (current + added >= cap) {
                    current = cap;
                    ts = now;
                } else if (added > 0) {
                    current += added;
                    ts += ceilDiv(added * period, rate);
                }
            }
        } else if (ts - now > fullMs) {
            ts = now;
        }
        long allowed = 0;
        long retry = 0;
        if (current >= SCALE) {
            current -= SCALE;
            allowed = 1;
        } else {
            retry = ts + ceilDiv((SCALE - current) * period, rate) - now;
        }
        tokens = current;
        long reset = Math.max(0, ts + ceilDiv((cap - current) * period, rate) - now);
        return new long[] {allowed, current / SCALE, retry, reset};
    }

    private static long ceilDiv(long a, long b) {
        return -Math.floorDiv(-a, b);
    }
}
