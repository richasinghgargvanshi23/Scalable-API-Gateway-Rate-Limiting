package com.richasingh.apigateway.common.model;

/**
 * Upper and lower bounds for Token Bucket policy values.
 *
 * <p>These bounds are a contract between three places: the database CHECK constraints on
 * {@code rate_limit_configs}, validation in the admin service, and the gateway's Lua script.
 * The script stores tokens as integer milli-tokens in Lua doubles, which represent integers exactly only
 * up to 2^53. The largest intermediate value it computes is roughly
 * {@code (capacity * 1000) * (period in ms)}; with the maxima below that is
 * {@code 10^8 * 3.6 * 10^6 = 3.6 * 10^14}, safely below 2^53 (about 9.007 * 10^15).
 */
public final class RateLimitBounds {

    public static final int MIN_BURST_CAPACITY = 1;
    public static final int MAX_BURST_CAPACITY = 100_000;

    public static final int MIN_REPLENISH_TOKENS = 1;
    public static final int MAX_REPLENISH_TOKENS = 100_000;

    public static final int MIN_REPLENISH_PERIOD_SECONDS = 1;
    public static final int MAX_REPLENISH_PERIOD_SECONDS = 3_600;

    /** Scale factor of the fixed-point token representation used by the Lua script. */
    public static final int MILLI_TOKENS_PER_TOKEN = 1_000;

    private RateLimitBounds() {
        // constants only
    }
}
