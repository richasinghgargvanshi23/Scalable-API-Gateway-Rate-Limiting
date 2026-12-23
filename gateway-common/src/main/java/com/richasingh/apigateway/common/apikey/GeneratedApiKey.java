package com.richasingh.apigateway.common.apikey;

import java.util.Objects;

/**
 * A newly generated API key.
 *
 * @param value         the full secret key; shown to the administrator once and never stored
 * @param displayPrefix the non-secret leading characters ({@code agw_} plus 8 random characters), stored for display
 */
public record GeneratedApiKey(String value, String displayPrefix) {

    public GeneratedApiKey {
        Objects.requireNonNull(value, "value must not be null");
        Objects.requireNonNull(displayPrefix, "displayPrefix must not be null");
    }

    /** Never print the secret. */
    @Override
    public String toString() {
        return "GeneratedApiKey[value=****, displayPrefix=" + displayPrefix + "]";
    }
}
