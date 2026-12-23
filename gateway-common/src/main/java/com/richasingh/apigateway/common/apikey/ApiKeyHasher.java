package com.richasingh.apigateway.common.apikey;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.Objects;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Computes the stored form of an API key: lower-case hex {@code HMAC-SHA256(pepper, key)}, 64 characters.
 *
 * <p>The admin service hashes a key when it is created and the gateway hashes every presented key, so both must
 * use this one implementation. The pepper is a server secret that never reaches the database: a leaked
 * {@code api_keys} table alone does not allow anyone to test candidate keys.
 *
 * <p>Thread-safe: a new {@link Mac} is created per call ({@code Mac} instances are not thread-safe).
 */
public final class ApiKeyHasher {

    /** HMAC-SHA256 keys shorter than the 32-byte output size weaken the construction. */
    public static final int MIN_PEPPER_BYTES = 32;

    private static final String ALGORITHM = "HmacSHA256";

    private final SecretKeySpec key;

    /**
     * @param pepper at least {@value #MIN_PEPPER_BYTES} secret bytes; the array is copied
     */
    public ApiKeyHasher(byte[] pepper) {
        Objects.requireNonNull(pepper, "pepper must not be null");
        if (pepper.length < MIN_PEPPER_BYTES) {
            throw new IllegalArgumentException("pepper must be at least " + MIN_PEPPER_BYTES + " bytes");
        }
        this.key = new SecretKeySpec(pepper.clone(), ALGORITHM);
    }

    /**
     * @return the 64-character lower-case hex hash of {@code apiKey}
     */
    public String hash(String apiKey) {
        Objects.requireNonNull(apiKey, "apiKey must not be null");
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(key);
            return HexFormat.of().formatHex(mac.doFinal(apiKey.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            // HmacSHA256 is mandatory in every Java SE implementation, so this indicates a broken runtime.
            throw new IllegalStateException("HmacSHA256 is not available", ex);
        }
    }

    /** Never print the pepper. */
    @Override
    public String toString() {
        return "ApiKeyHasher[pepper=****]";
    }
}
