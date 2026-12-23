package com.richasingh.apigateway.gateway.ratelimit;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.reactor.circuitbreaker.operator.CircuitBreakerOperator;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Takes one token from a bucket in Redis with the token-bucket Lua script ({@code ratelimit/token_bucket.lua}).
 *
 * <ul>
 *   <li><b>One round trip</b> per request: {@code EVALSHA} (Spring falls back to {@code EVAL} once if Redis does not
 *       know the script yet, for example after a restart). The script reads, refills, takes and writes atomically.</li>
 *   <li><b>One clock</b>: the script uses Redis server time, so gateway instances with skewed clocks share buckets
 *       correctly.</li>
 *   <li><b>Bounded waiting</b>: each call may take at most {@code redis-timeout}. Calls are never retried.</li>
 *   <li><b>No retry storm</b>: a circuit breaker opens after repeated failures; while it is open no Redis call is
 *       made at all, and after {@code wait-duration-in-open-state} a few trial calls decide whether it closes.</li>
 *   <li><b>Off the Redis thread</b>: Lettuce delivers every reply of a connection on one I/O thread. The decision is
 *       handed to Reactor's parallel workers at once, so the rest of the request (writing a {@code 429}, starting
 *       the proxy call, logging) never runs on that thread. Otherwise replies queue behind that work, and under
 *       concurrent load checks exceed the timeout although Redis answered in time (seen in the demo script).</li>
 * </ul>
 *
 * <p>Any failure (timeout, connection error, script error, open breaker) is signalled as
 * {@link RateLimitUnavailableException}; the caller applies the service's fail mode. Log lines name only the
 * failure type, never keys or connection details.
 *
 * <p>Call results are counted per {@link CallResult} ({@code gateway.ratelimit.redis.calls}), and the circuit breaker
 * is kept in its own registry so its standard Resilience4j metrics ({@code name="rate-limit-redis"}) can be bound.
 */
@Component
public class TokenBucketRateLimiter {

    static final String SCRIPT_LOCATION = "ratelimit/token_bucket.lua";

    /** The script exactly as Redis runs it in production; tests run the same object with a fixed time. */
    @SuppressWarnings("rawtypes")
    static final RedisScript<List> SCRIPT = RedisScript.of(new ClassPathResource(SCRIPT_LOCATION), List.class);

    /** Production time argument: empty, so the script reads Redis server time. */
    static final String SERVER_TIME = "";

    /** Name of the Redis circuit breaker (the {@code name} label of its Resilience4j metrics). */
    public static final String CIRCUIT_BREAKER_NAME = "rate-limit-redis";

    /** Result of one bucket update ({@code result} label of {@code gateway.ratelimit.redis.calls}). */
    public enum CallResult {
        /** Redis answered and the decision was made. */
        SUCCESS,
        /** No answer within {@code redis-timeout}. */
        TIMEOUT,
        /** Connection or script error, or a malformed reply. */
        ERROR,
        /** Not attempted: the circuit breaker is open. */
        CIRCUIT_OPEN
    }

    private static final Logger log = LoggerFactory.getLogger(TokenBucketRateLimiter.class);

    private final ReactiveStringRedisTemplate redis;
    private final Duration timeout;
    private final CircuitBreakerRegistry breakers;
    private final CircuitBreaker breaker;
    private final AtomicBoolean degraded = new AtomicBoolean();
    private final Map<CallResult, AtomicLong> calls = new EnumMap<>(CallResult.class);

    public TokenBucketRateLimiter(ReactiveStringRedisTemplate redis, RateLimitProperties properties) {
        this.redis = redis;
        this.timeout = properties.redisTimeout();
        this.breakers = CircuitBreakerRegistry.of(circuitBreakerConfig(properties.circuitBreaker()));
        this.breaker = circuitBreaker(breakers, properties.circuitBreaker());
        for (CallResult result : CallResult.values()) {
            calls.put(result, new AtomicLong());
        }
    }

    /** Takes one token from the bucket at {@code bucketKey}, sized by {@code policy}. */
    public Mono<RateLimitDecision> tryConsume(String bucketKey, TokenBucketPolicy policy) {
        return tryConsume(bucketKey, policy, SERVER_TIME);
    }

    Mono<RateLimitDecision> tryConsume(String bucketKey, TokenBucketPolicy policy, String nowMillis) {
        List<String> args = List.of(Integer.toString(policy.burstCapacity()),
                Integer.toString(policy.replenishTokens()), Long.toString(policy.replenishPeriodMillis()), "1",
                nowMillis);
        // Deferred: while the circuit is open, not even the command is built.
        return Flux.defer(() -> redis.execute(SCRIPT, List.of(bucketKey), args))
                .collectList()
                .timeout(timeout)
                .publishOn(Schedulers.parallel())
                .map(reply -> RateLimitDecision.fromScriptReply(reply, policy.burstCapacity()))
                .transformDeferred(CircuitBreakerOperator.of(breaker))
                .doOnNext(ignored -> {
                    calls.get(CallResult.SUCCESS).incrementAndGet();
                    recovered();
                })
                .onErrorMap(failure -> !(failure instanceof RateLimitUnavailableException), this::unavailable);
    }

    private RateLimitUnavailableException unavailable(Throwable failure) {
        if (failure instanceof CallNotPermittedException) {
            calls.get(CallResult.CIRCUIT_OPEN).incrementAndGet();
            return new RateLimitUnavailableException(failure);
        }
        calls.get(failure instanceof TimeoutException ? CallResult.TIMEOUT : CallResult.ERROR).incrementAndGet();
        if (degraded.compareAndSet(false, true)) {
            log.warn("Rate limiting is unavailable: Redis bucket update failed ({}). Each service's fail mode applies "
                    + "until Redis responds again", failure.getClass().getSimpleName());
        } else {
            log.debug("Redis bucket update failed ({})", failure.getClass().getSimpleName());
        }
        return new RateLimitUnavailableException(failure);
    }

    private void recovered() {
        if (degraded.compareAndSet(true, false)) {
            log.info("Rate limiting is available again: Redis bucket updates succeed");
        }
    }

    CircuitBreaker.State circuitState() {
        return breaker.getState();
    }

    /** Bucket updates so far with the given result. */
    public long calls(CallResult result) {
        return calls.get(result).get();
    }

    /** The registry holding only the Redis circuit breaker, for binding its metrics. */
    public CircuitBreakerRegistry circuitBreakerRegistry() {
        return breakers;
    }

    private static CircuitBreakerConfig circuitBreakerConfig(RateLimitProperties.CircuitBreaker settings) {
        return CircuitBreakerConfig.custom()
                .failureRateThreshold(settings.failureRateThreshold())
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(settings.slidingWindowSize())
                .minimumNumberOfCalls(settings.minimumNumberOfCalls())
                .waitDurationInOpenState(settings.waitDurationInOpenState())
                .permittedNumberOfCallsInHalfOpenState(settings.permittedCallsInHalfOpenState())
                .automaticTransitionFromOpenToHalfOpenEnabled(false)
                .build();
    }

    private static CircuitBreaker circuitBreaker(CircuitBreakerRegistry registry,
                                                 RateLimitProperties.CircuitBreaker settings) {
        CircuitBreaker breaker = registry.circuitBreaker(CIRCUIT_BREAKER_NAME);
        breaker.getEventPublisher().onStateTransition(event -> {
            switch (event.getStateTransition().getToState()) {
                case OPEN -> log.warn("Rate-limit Redis circuit opened: Redis is not called for {}; each service's "
                        + "fail mode applies meanwhile", settings.waitDurationInOpenState());
                case CLOSED -> log.info("Rate-limit Redis circuit closed again");
                default -> log.debug("Rate-limit Redis circuit: {}", event.getStateTransition());
            }
        });
        return breaker;
    }
}
