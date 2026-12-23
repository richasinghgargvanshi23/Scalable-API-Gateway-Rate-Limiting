package com.richasingh.apigateway.admin.support;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Random test credentials, generated at runtime so no secret is written into the source code.
 */
public final class TestSecrets {

    private static final SecureRandom RANDOM = new SecureRandom();

    private TestSecrets() {
    }

    /** A JWT signing secret: 48 random bytes in standard Base64, like {@code openssl rand -base64 48}. */
    public static String jwtSecret() {
        return jwtSecretOfBytes(48);
    }

    /** {@code byteCount} random bytes in standard Base64. */
    public static String jwtSecretOfBytes(int byteCount) {
        byte[] bytes = new byte[byteCount];
        RANDOM.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    /** An API key pepper: 32 random bytes in standard Base64 (the minimum accepted length). */
    public static String apiKeyPepper() {
        return jwtSecretOfBytes(32);
    }

    /** A management (Prometheus scrape) token: 32 random bytes in standard Base64 (the minimum accepted). */
    public static String managementToken() {
        return jwtSecretOfBytes(32);
    }

    /** A password of 24 characters (18 random bytes, Base64 URL-safe). */
    public static String password() {
        return base64(18);
    }

    /** A valid, unique username such as {@code admin-3f9a1c2b}. */
    public static String username(String prefix) {
        byte[] bytes = new byte[4];
        RANDOM.nextBytes(bytes);
        return prefix + "-" + HexFormat.of().formatHex(bytes);
    }

    private static String base64(int byteCount) {
        byte[] bytes = new byte[byteCount];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
