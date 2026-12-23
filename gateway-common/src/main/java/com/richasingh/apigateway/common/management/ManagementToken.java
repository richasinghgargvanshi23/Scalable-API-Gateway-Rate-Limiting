package com.richasingh.apigateway.common.management;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The secret that authorises access to a service's management endpoints (Prometheus metrics and detailed health),
 * sent by the scraper as {@code Authorization: Bearer <token>}.
 *
 * <ul>
 *   <li>The configured value must be Base64 (standard or URL-safe alphabet, padding optional) of at least
 *       {@value #MIN_DECODED_BYTES} bytes, for example the output of {@code openssl rand -base64 32}. Leading and
 *       trailing whitespace (such as a newline from a file) is ignored.</li>
 *   <li>Only a SHA-256 digest of the token is kept. A presented token is hashed and compared with
 *       {@link MessageDigest#isEqual}, which takes the same time wherever the digests differ, and hashing first makes
 *       the comparison independent of the presented token's length.</li>
 *   <li>Error messages and {@link #toString()} never contain the token.</li>
 * </ul>
 */
public final class ManagementToken {

    /** Minimum entropy of a management token: 256 bits. */
    public static final int MIN_DECODED_BYTES = 32;

    /** Longer values are refused before hashing: no legitimate token comes close. */
    static final int MAX_LENGTH = 1024;

    private static final Pattern STANDARD = Pattern.compile("[A-Za-z0-9+/]+={0,2}");
    private static final Pattern URL_SAFE = Pattern.compile("[A-Za-z0-9_-]+={0,2}");
    private static final String BEARER_PREFIX = "bearer ";

    private final byte[] digest;

    private ManagementToken(byte[] digest) {
        this.digest = digest;
    }

    /**
     * Validates a configured token.
     *
     * @param configured  the configured value
     * @param settingName how the setting is named in error messages, for example
     *                    {@code "gateway.management.token (GATEWAY_MANAGEMENT_TOKEN)"}
     * @throws IllegalArgumentException if the value is missing, not Base64, or decodes to fewer than
     *                                  {@value #MIN_DECODED_BYTES} bytes; the message never contains the value
     */
    public static ManagementToken of(String configured, String settingName) {
        if (configured == null || configured.isBlank()) {
            throw new IllegalArgumentException(settingName + " is required: Base64 of at least " + MIN_DECODED_BYTES
                    + " random bytes, for example the output of 'openssl rand -base64 32'");
        }
        String token = configured.strip();
        byte[] decoded = decode(token, settingName);
        int length = decoded.length;
        Arrays.fill(decoded, (byte) 0);
        if (length < MIN_DECODED_BYTES) {
            throw new IllegalArgumentException(settingName + " must decode to at least " + MIN_DECODED_BYTES
                    + " bytes");
        }
        return new ManagementToken(sha256(token));
    }

    /** Whether {@code presented} is the configured token; {@code null} and oversized values never match. */
    public boolean matches(String presented) {
        if (presented == null || presented.isEmpty() || presented.length() > MAX_LENGTH) {
            return false;
        }
        return MessageDigest.isEqual(digest, sha256(presented));
    }

    /**
     * The credentials of an {@code Authorization: Bearer <credentials>} header (scheme case-insensitive).
     *
     * @return empty if the header is missing or uses another scheme; an empty string if the credentials are empty
     */
    public static Optional<String> bearerCredentials(String authorizationHeader) {
        if (authorizationHeader == null
                || authorizationHeader.length() < BEARER_PREFIX.length()
                || !authorizationHeader.substring(0, BEARER_PREFIX.length()).toLowerCase(Locale.ROOT)
                        .equals(BEARER_PREFIX)) {
            return Optional.empty();
        }
        return Optional.of(authorizationHeader.substring(BEARER_PREFIX.length()).strip());
    }

    private static byte[] decode(String token, String settingName) {
        if (token.length() > MAX_LENGTH) {
            throw new IllegalArgumentException(settingName + " is too long (at most " + MAX_LENGTH + " characters)");
        }
        try {
            if (STANDARD.matcher(token).matches()) {
                return Base64.getDecoder().decode(token);
            }
            if (URL_SAFE.matcher(token).matches()) {
                return Base64.getUrlDecoder().decode(token);
            }
        } catch (IllegalArgumentException ex) {
            // fall through: the message must not contain the value
        }
        throw new IllegalArgumentException(settingName + " must be Base64-encoded (standard or URL-safe alphabet)");
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            // SHA-256 is mandatory in every Java SE implementation.
            throw new IllegalStateException("SHA-256 is not available", ex);
        }
    }

    /** Never print the token or its digest. */
    @Override
    public String toString() {
        return "ManagementToken[****]";
    }
}
