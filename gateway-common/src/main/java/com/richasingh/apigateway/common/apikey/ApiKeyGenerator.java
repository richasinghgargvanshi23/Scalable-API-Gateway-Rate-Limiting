package com.richasingh.apigateway.common.apikey;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Generates API keys of the form {@code agw_} + Base64URL(32 random bytes), 47 characters in total.
 *
 * <ul>
 *   <li>32 bytes from {@link SecureRandom} give 256 bits of entropy, so guessing a key is infeasible and a fast
 *       keyed hash (not BCrypt) is enough to protect the stored value.</li>
 *   <li>The fixed {@code agw_} prefix lets secret scanners recognise leaked keys.</li>
 *   <li>The display prefix is the first 12 characters ({@code agw_} plus 8 random characters). It identifies a key
 *       in lists without revealing enough to use it.</li>
 * </ul>
 */
public final class ApiKeyGenerator {

    public static final String KEY_PREFIX = "agw_";
    public static final int RANDOM_BYTES = 32;
    /** {@code agw_} plus 8 random characters; matches {@code api_keys.key_prefix VARCHAR(12)}. */
    public static final int DISPLAY_PREFIX_LENGTH = 12;

    /** 32 bytes in unpadded Base64URL are exactly 43 characters. */
    private static final Pattern FORMAT = Pattern.compile("^agw_[A-Za-z0-9_-]{43}$");

    private final SecureRandom random;

    public ApiKeyGenerator() {
        this(new SecureRandom());
    }

    /** For tests that need a specific random source. */
    public ApiKeyGenerator(SecureRandom random) {
        this.random = Objects.requireNonNull(random, "random must not be null");
    }

    public GeneratedApiKey generate() {
        byte[] bytes = new byte[RANDOM_BYTES];
        random.nextBytes(bytes);
        String key = KEY_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        return new GeneratedApiKey(key, key.substring(0, DISPLAY_PREFIX_LENGTH));
    }

    /**
     * @return whether {@code candidate} has the exact shape of a generated key (cheap pre-check before hashing)
     */
    public static boolean isWellFormed(String candidate) {
        return candidate != null && FORMAT.matcher(candidate).matches();
    }
}
