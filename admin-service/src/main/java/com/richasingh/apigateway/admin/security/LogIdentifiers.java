package com.richasingh.apigateway.admin.security;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.Objects;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * Pseudonymous identifiers for log lines, so raw usernames never appear in logs.
 *
 * <p>{@code user#<12 hex characters>} is the start of {@code HMAC-SHA256(logKey, normalizedUsername)}. The same
 * account always gets the same identifier, so log lines can be correlated across instances; without the key the
 * identifier cannot be reversed, so a password typed into the username field cannot be recovered from the logs.
 *
 * <p>The logging key is itself derived from the JWT signing secret
 * ({@code logKey = HMAC-SHA256(jwtSecret, "apigateway-admin/log-identifier/v1")}), so it is never stored or
 * configured separately and never leaves this class. Consequence: rotating {@code ADMIN_JWT_SECRET} also
 * changes every logging identifier.
 */
@Component
public class LogIdentifiers {

    private static final String ALGORITHM = "HmacSHA256";
    private static final byte[] KEY_DERIVATION_LABEL =
            "apigateway-admin/log-identifier/v1".getBytes(StandardCharsets.UTF_8);
    private static final int HEX_CHARACTERS = 12;

    private final SecretKeySpec logKey;

    public LogIdentifiers(AdminSecurityProperties properties) {
        this.logKey = new SecretKeySpec(hmac(new SecretKeySpec(properties.jwt().secretBytes(), ALGORITHM),
                KEY_DERIVATION_LABEL), ALGORITHM);
    }

    /**
     * @param normalizedUsername any user-supplied username (it does not need to exist or be valid)
     * @return a stable, non-reversible identifier such as {@code user#3f9a1c2b7d04}
     */
    public String forUsername(String normalizedUsername) {
        Objects.requireNonNull(normalizedUsername, "normalizedUsername must not be null");
        byte[] digest = hmac(logKey, normalizedUsername.getBytes(StandardCharsets.UTF_8));
        return "user#" + HexFormat.of().formatHex(digest).substring(0, HEX_CHARACTERS);
    }

    private static byte[] hmac(SecretKeySpec key, byte[] data) {
        try {
            // Mac instances are not thread-safe, so each call gets its own.
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(key);
            return mac.doFinal(data);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 is not available", ex);
        }
    }

    /** Never print the key. */
    @Override
    public String toString() {
        return "LogIdentifiers[HmacSHA256, key=****]";
    }
}
