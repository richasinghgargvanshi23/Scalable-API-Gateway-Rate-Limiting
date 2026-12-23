package com.richasingh.apigateway.admin.apikey;

import com.richasingh.apigateway.common.apikey.ApiKeyHasher;
import java.util.Base64;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * API key settings, bound from {@code admin.api-keys.*} and checked at startup.
 *
 * @param pepper the HMAC secret used to hash API keys (from {@code API_KEY_PEPPER}): standard Base64 that decodes to
 *               at least 32 bytes, for example the output of {@code openssl rand -base64 48}. The gateway must use the
 *               same value, otherwise no key would ever match. Changing it invalidates every existing key.
 */
@ConfigurationProperties("admin.api-keys")
public record ApiKeyProperties(String pepper) {

    public ApiKeyProperties {
        if (pepper == null || pepper.isBlank()) {
            throw new IllegalArgumentException(
                    "admin.api-keys.pepper is required: set the API_KEY_PEPPER environment variable");
        }
        if (decode(pepper).length < ApiKeyHasher.MIN_PEPPER_BYTES) {
            throw new IllegalArgumentException("admin.api-keys.pepper (API_KEY_PEPPER) must decode to at least "
                    + ApiKeyHasher.MIN_PEPPER_BYTES + " bytes");
        }
    }

    /** @return the decoded pepper (a new copy on every call) */
    public byte[] pepperBytes() {
        return decode(pepper);
    }

    /** Standard Base64; whitespace is ignored. The error message never contains the value. */
    private static byte[] decode(String value) {
        try {
            return Base64.getDecoder().decode(value.replaceAll("\\s", ""));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(
                    "admin.api-keys.pepper (API_KEY_PEPPER) must be standard Base64-encoded");
        }
    }

    /** Never print the pepper. */
    @Override
    public String toString() {
        return "ApiKeyProperties[pepper=****]";
    }
}
