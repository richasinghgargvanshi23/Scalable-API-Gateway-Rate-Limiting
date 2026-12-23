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
 * Per-client-IP throttle for the login endpoint: at most {@code ip-max-requests} login requests per
 * {@code ip-window}, counted in Redis so every instance shares the limit.
 *
 * <p>Key: {@code apigw:adminlogin-ip:{bucket}}, where the bucket comes from {@link ClientAddresses#bucket(String)}.
 * The prefix differs from the username keys ({@code apigw:adminlogin:...}), so no username can ever address an IP
 * counter. Redis errors become {@link LoginUnavailableException} (fail closed).
 */
@Service
public class LoginRateLimiter {

    public static final String KEY_PREFIX = "apigw:adminlogin-ip:";

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> COUNT_SCRIPT =
            RedisScript.of(new ClassPathResource("scripts/admin_login_ip_limit.lua"), List.class);

    private final StringRedisTemplate redis;
    private final AdminSecurityProperties.Login settings;

    public LoginRateLimiter(StringRedisTemplate redis, AdminSecurityProperties properties) {
        this.redis = redis;
        this.settings = properties.login();
    }

    /**
     * Counts one login request from {@code remoteAddress}.
     *
     * @throws LoginRateLimitedException if the client exceeded its limit for the current window
     * @throws LoginUnavailableException if Redis cannot be reached
     */
    public void check(String remoteAddress) {
        List<?> reply;
        try {
            reply = redis.execute(COUNT_SCRIPT, List.of(key(remoteAddress)),
                    Long.toString(settings.ipWindow().toMillis()));
        } catch (DataAccessException ex) {
            throw new LoginUnavailableException(ex);
        }
        Objects.requireNonNull(reply, "login rate limit script returned no result");
        long count = ((Number) reply.get(0)).longValue();
        if (count > settings.ipMaxRequests()) {
            throw new LoginRateLimitedException(Duration.ofMillis(((Number) reply.get(1)).longValue()));
        }
    }

    /** The Redis key for a remote address. */
    public static String key(String remoteAddress) {
        return KEY_PREFIX + ClientAddresses.bucket(remoteAddress);
    }
}
