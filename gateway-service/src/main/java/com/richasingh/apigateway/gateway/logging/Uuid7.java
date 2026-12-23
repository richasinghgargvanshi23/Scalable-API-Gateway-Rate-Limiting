package com.richasingh.apigateway.gateway.logging;

import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Generates version 7 UUIDs (RFC 9562): a 48-bit Unix timestamp in milliseconds followed by 74 random bits.
 *
 * <p>Used for {@code request_logs.log_id}. Ids created close together sort close together, so the unique index
 * receives new keys at its right edge instead of at random positions. Two ids can only collide if they are created
 * in the same millisecond and draw the same 74 random bits; that is negligible, not impossible.
 */
public final class Uuid7 {

    private static final long VERSION_7 = 0x7000L;
    private static final long VARIANT_RFC = 0x8000_0000_0000_0000L;

    private Uuid7() {
    }

    public static UUID next() {
        return next(System.currentTimeMillis());
    }

    static UUID next(long unixMillis) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        long mostSignificant = (unixMillis & 0xFFFF_FFFF_FFFFL) << 16 | VERSION_7 | (random.nextLong() & 0x0FFFL);
        long leastSignificant = VARIANT_RFC | (random.nextLong() & 0x3FFF_FFFF_FFFF_FFFFL);
        return new UUID(mostSignificant, leastSignificant);
    }

    /** True for an RFC 9562 variant UUID of version 7. */
    public static boolean isUuid7(UUID id) {
        return id != null && id.version() == 7 && id.variant() == 2;
    }

    /** The millisecond timestamp stored in a version 7 UUID. */
    static long unixMillisOf(UUID id) {
        return id.getMostSignificantBits() >>> 16;
    }
}
