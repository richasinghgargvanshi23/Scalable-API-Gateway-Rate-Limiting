package com.richasingh.apigateway.common.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigInteger;
import org.junit.jupiter.api.Test;

class RateLimitBoundsTest {

    /** Largest integer a Lua (IEEE-754 double) number represents exactly: 2^53. */
    private static final BigInteger EXACT_DOUBLE_INTEGER_LIMIT = BigInteger.TWO.pow(53);

    @Test
    void largestTokenBucketIntermediateValueIsExactInLuaDoubles() {
        BigInteger capacityMilliTokens = BigInteger.valueOf(RateLimitBounds.MAX_BURST_CAPACITY)
                .multiply(BigInteger.valueOf(RateLimitBounds.MILLI_TOKENS_PER_TOKEN));
        BigInteger replenishMilliTokens = BigInteger.valueOf(RateLimitBounds.MAX_REPLENISH_TOKENS)
                .multiply(BigInteger.valueOf(RateLimitBounds.MILLI_TOKENS_PER_TOKEN));
        BigInteger periodMs = BigInteger.valueOf(RateLimitBounds.MAX_REPLENISH_PERIOD_SECONDS)
                .multiply(BigInteger.valueOf(1_000));

        // The script computes cap * period (full refill time) and elapsed * replenish with elapsed <= full refill time.
        BigInteger fullRefillProduct = capacityMilliTokens.multiply(periodMs);
        BigInteger maxElapsedMs = fullRefillProduct.divide(replenishMilliTokens).add(BigInteger.ONE);
        BigInteger refillProduct = maxElapsedMs.multiply(replenishMilliTokens);

        assertThat(fullRefillProduct).isLessThan(EXACT_DOUBLE_INTEGER_LIMIT);
        assertThat(refillProduct).isLessThan(EXACT_DOUBLE_INTEGER_LIMIT);
    }

    @Test
    void lowerBoundsArePositive() {
        assertThat(RateLimitBounds.MIN_BURST_CAPACITY).isPositive();
        assertThat(RateLimitBounds.MIN_REPLENISH_TOKENS).isPositive();
        assertThat(RateLimitBounds.MIN_REPLENISH_PERIOD_SECONDS).isPositive();
    }
}
