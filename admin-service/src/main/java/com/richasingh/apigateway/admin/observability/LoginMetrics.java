package com.richasingh.apigateway.admin.observability;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

/**
 * {@value #LOGIN_ATTEMPTS}: admin login attempts that reached the login service, labelled {@code result} with one
 * of the fixed values of {@link Result}. Never labelled with a username, an IP address or anything else a caller
 * sends. Requests rejected before the login service (malformed or oversized body, invalid fields) are not counted.
 */
@Component
public class LoginMetrics implements MeterBinder {

    public static final String LOGIN_ATTEMPTS = "admin.login.attempts";

    /** Outcome of one login attempt; the {@code result} label is the lower-case name. */
    public enum Result {
        /** A token was issued. */
        SUCCESS,
        /** Wrong username or password, or a disabled account (401). */
        INVALID_CREDENTIALS,
        /** The username is locked, or this attempt locked it (429). */
        LOCKED,
        /** Too many login requests from this client address (429). */
        THROTTLED,
        /** Every password-check slot was busy (503). */
        CAPACITY,
        /** Redis or the database could not be reached (503). */
        UNAVAILABLE,
        /** Refused before any check, for example a password longer than BCrypt accepts (400). */
        REJECTED;

        public String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private final Map<Result, AtomicLong> counts = new EnumMap<>(Result.class);

    public LoginMetrics() {
        for (Result result : Result.values()) {
            counts.put(result, new AtomicLong());
        }
    }

    public void record(Result result) {
        counts.get(result).incrementAndGet();
    }

    public long count(Result result) {
        return counts.get(result).get();
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        for (Result result : Result.values()) {
            FunctionCounter.builder(LOGIN_ATTEMPTS, counts.get(result), AtomicLong::get)
                    .description("Admin login attempts by result")
                    .tag("result", result.label())
                    .register(registry);
        }
    }
}
