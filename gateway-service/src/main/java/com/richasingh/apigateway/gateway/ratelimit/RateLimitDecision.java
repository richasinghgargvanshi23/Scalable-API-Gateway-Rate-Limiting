package com.richasingh.apigateway.gateway.ratelimit;

import java.util.ArrayList;
import java.util.List;

/**
 * The answer of one bucket update.
 *
 * @param allowed       whether the request may proceed (one token was taken)
 * @param limit         the bucket's capacity ({@code X-RateLimit-Limit})
 * @param remaining     whole tokens left after this request ({@code X-RateLimit-Remaining})
 * @param retryAfterMs  for a rejected request: time until one token is available; 0 if allowed
 * @param resetMs       time until the bucket is full again ({@code X-RateLimit-Reset})
 */
public record RateLimitDecision(boolean allowed, long limit, long remaining, long retryAfterMs, long resetMs) {

    /**
     * Reads the script's reply {@code {allowed, remaining, retry_ms, reset_ms}}. Redis may deliver it as one array
     * or as its elements; both shapes are accepted.
     *
     * @throws IllegalStateException if the reply does not have that shape
     */
    static RateLimitDecision fromScriptReply(List<?> reply, long limit) {
        List<Long> values = new ArrayList<>(4);
        flatten(reply, values);
        if (values.size() != 4) {
            throw new IllegalStateException("Unexpected token bucket reply with " + values.size() + " values");
        }
        long allowed = values.get(0);
        if (allowed != 0 && allowed != 1) {
            throw new IllegalStateException("Unexpected token bucket reply: allowed=" + allowed);
        }
        return new RateLimitDecision(allowed == 1, limit, values.get(1), values.get(2), values.get(3));
    }

    private static void flatten(Object value, List<Long> into) {
        if (value instanceof List<?> list) {
            for (Object element : list) {
                flatten(element, into);
            }
        } else if (value instanceof Number number) {
            into.add(number.longValue());
        } else {
            throw new IllegalStateException("Unexpected token bucket reply element: "
                    + (value == null ? "null" : value.getClass().getSimpleName()));
        }
    }
}
