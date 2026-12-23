package com.richasingh.apigateway.gateway.auth;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * Limits failed API-key attempts per caller address (architecture section 7.2), shared by all gateway instances
 * through Redis: at most {@code max-failures} failures per fixed {@code window}; further attempts with an unknown key
 * get 429 until the window ends.
 *
 * <p>It protects PostgreSQL from floods of random keys (each unknown key costs one indexed query) and slows down
 * key guessing, which is already infeasible against 256-bit keys.
 *
 * <p><b>Fails open:</b> if Redis is unreachable or slower than {@code redis-timeout}, the attempt is neither checked
 * nor counted and authentication proceeds normally. The change of state is logged once, not per request.
 */
@Component
public class AuthFailureThrottle {

    static final String KEY_PREFIX = "apigw:auth-fail:";

    /** Counts one failure; the window starts with the first failure and is never extended by later ones. */
    static final RedisScript<Long> RECORD_FAILURE = RedisScript.of("""
            local count = redis.call('INCR', KEYS[1])
            if redis.call('PTTL', KEYS[1]) < 0 then
              redis.call('PEXPIRE', KEYS[1], ARGV[1])
            end
            return count
            """, Long.class);

    /** Milliseconds until the address may try again, or 0 if it is not blocked. */
    static final RedisScript<Long> BLOCKED_FOR = RedisScript.of("""
            local count = tonumber(redis.call('GET', KEYS[1]) or '0')
            if count < tonumber(ARGV[1]) then
              return 0
            end
            local ttl = redis.call('PTTL', KEYS[1])
            if ttl < 1 then
              return 1
            end
            return ttl
            """, Long.class);

    private static final Logger log = LoggerFactory.getLogger(AuthFailureThrottle.class);

    private final ReactiveStringRedisTemplate redis;
    private final GatewayAuthProperties.Throttle settings;
    private final AtomicBoolean degraded = new AtomicBoolean();
    private final AtomicLong unavailable = new AtomicLong();

    public AuthFailureThrottle(ReactiveStringRedisTemplate redis, GatewayAuthProperties properties) {
        this.redis = redis;
        this.settings = properties.throttle();
    }

    /** Throttle checks or updates skipped because Redis did not answer (fail-open). */
    public long unavailable() {
        return unavailable.get();
    }

    /** How long the address is still blocked; empty if it is not blocked or the check could not be made. */
    public Mono<Duration> blockedFor(String address) {
        if (!settings.enabled()) {
            return Mono.empty();
        }
        return redis.execute(BLOCKED_FOR, List.of(KEY_PREFIX + address),
                        List.of(Integer.toString(settings.maxFailures())))
                .next()
                .timeout(settings.redisTimeout())
                .doOnNext(ignored -> recovered())
                .filter(millis -> millis > 0)
                .map(Duration::ofMillis)
                .onErrorResume(failure -> failedOpen(failure));
    }

    /** Counts a failed attempt; never fails the request. */
    public Mono<Void> recordFailure(String address) {
        if (!settings.enabled()) {
            return Mono.empty();
        }
        return redis.execute(RECORD_FAILURE, List.of(KEY_PREFIX + address),
                        List.of(Long.toString(settings.window().toMillis())))
                .next()
                .timeout(settings.redisTimeout())
                .doOnNext(ignored -> recovered())
                .onErrorResume(failure -> failedOpen(failure))
                .then();
    }

    private <T> Mono<T> failedOpen(Throwable failure) {
        unavailable.incrementAndGet();
        if (degraded.compareAndSet(false, true)) {
            log.warn("Failed-authentication throttle is unavailable ({}); authenticating without it until Redis "
                    + "responds again", failure.getClass().getSimpleName());
        }
        return Mono.empty();
    }

    private void recovered() {
        if (degraded.compareAndSet(true, false)) {
            log.info("Failed-authentication throttle is available again");
        }
    }
}
