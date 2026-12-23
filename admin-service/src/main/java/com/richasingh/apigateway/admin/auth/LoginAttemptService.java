package com.richasingh.apigateway.admin.auth;

import com.richasingh.apigateway.admin.security.AdminSecurityProperties;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

/**
 * Per-username login attempt budget and lockout, kept in Redis so every admin-service instance shares it.
 *
 * <p>Key: {@code apigw:adminlogin:{normalizedUsername}}. Before any password check, {@link #reserve(String)}
 * atomically takes one attempt from the budget ({@code scripts/admin_login_attempt.lua}). At most
 * {@code max-attempts} reservations are granted per counter lifetime, so at most that many password checks can
 * happen, even when many requests arrive at the same time. A failed check keeps its reservation; a successful
 * login calls {@link #reset(String)}. Redis errors become {@link LoginUnavailableException} (fail closed).
 */
@Service
public class LoginAttemptService {

    public static final String KEY_PREFIX = "apigw:adminlogin:";

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> RESERVE_SCRIPT =
            RedisScript.of(new ClassPathResource("scripts/admin_login_attempt.lua"), List.class);

    /** Outcome of a reservation. */
    public enum ReservationStatus {
        /** Attempt granted; the username is still below the threshold. */
        RESERVED,
        /** The last attempt was granted and the lockout has started; a successful login clears it. */
        RESERVED_LAST,
        /** No attempt granted: the username is locked. Nothing was incremented. */
        LOCKED
    }

    /**
     * @param attempt   the attempt number granted (for {@code LOCKED}: the current count, never above the threshold)
     * @param status    what the reservation did
     * @param remaining remaining lifetime of the counter (for a lock: time until it ends)
     */
    public record Reservation(long attempt, ReservationStatus status, Duration remaining) {

        /** True if a password check may run. */
        public boolean granted() {
            return status != ReservationStatus.LOCKED;
        }
    }

    private final StringRedisTemplate redis;
    private final AdminSecurityProperties.Lockout lockout;

    public LoginAttemptService(StringRedisTemplate redis, AdminSecurityProperties properties) {
        this.redis = redis;
        this.lockout = properties.lockout();
    }

    /**
     * Atomically reserves one login attempt for the username (see the class comment).
     */
    public Reservation reserve(String normalizedUsername) {
        List<?> reply;
        try {
            reply = redis.execute(RESERVE_SCRIPT, List.of(key(normalizedUsername)),
                    Integer.toString(lockout.maxAttempts()),
                    Long.toString(lockout.failureWindow().toMillis()),
                    Long.toString(lockout.lockoutDuration().toMillis()));
        } catch (DataAccessException ex) {
            throw new LoginUnavailableException(ex);
        }
        Objects.requireNonNull(reply, "login attempt script returned no result");
        long attempt = ((Number) reply.get(0)).longValue();
        long remainingMillis = ((Number) reply.get(1)).longValue();
        ReservationStatus status = ReservationStatus.values()[((Number) reply.get(2)).intValue()];
        Duration remaining = remainingMillis < 0 ? lockout.lockoutDuration() : Duration.ofMillis(remainingMillis);
        return new Reservation(attempt, status, remaining);
    }

    /**
     * Clears the username's counter after a successful login (this also ends a lockout started by the
     * successful attempt itself).
     */
    public void reset(String normalizedUsername) {
        try {
            redis.delete(key(normalizedUsername));
        } catch (DataAccessException ex) {
            throw new LoginUnavailableException(ex);
        }
    }

    /** The Redis key for a username. */
    public static String key(String normalizedUsername) {
        return KEY_PREFIX + Objects.requireNonNull(normalizedUsername, "normalizedUsername must not be null");
    }
}
