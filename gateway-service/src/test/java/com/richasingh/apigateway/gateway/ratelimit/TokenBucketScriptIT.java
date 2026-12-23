package com.richasingh.apigateway.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.richasingh.apigateway.gateway.ratelimit.TokenBucketPolicy.Scope;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The production token-bucket Lua script against a real Redis 8.10.5 (architecture section 5.7).
 *
 * <p>Deterministic tests pass a frozen time to the script (the only difference from production, where the argument
 * is empty and Redis {@code TIME} is used); the real-time tests use Redis time. Two limiters on two separate
 * connection factories stand for two gateway instances.
 */
class TokenBucketScriptIT {

    private static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:8.10.5"))
            .withExposedPorts(6379);

    private static LettuceConnectionFactory firstConnection;
    private static LettuceConnectionFactory secondConnection;
    private static ReactiveStringRedisTemplate redis;
    private static TokenBucketRateLimiter instanceA;
    private static TokenBucketRateLimiter instanceB;

    private static final long T = 1_800_000_000_000L;

    private String key;

    @BeforeAll
    static void startRedis() {
        REDIS.start();
        firstConnection = connect();
        secondConnection = connect();
        redis = new ReactiveStringRedisTemplate(firstConnection);
        // Generous timeout: these tests check the algorithm, not Redis latency on a busy test machine.
        RateLimitProperties defaults = RateLimitSettingsTest.defaults();
        RateLimitProperties settings = new RateLimitProperties(true, Duration.ofSeconds(10),
                defaults.policyRefreshInterval(), defaults.policyLoadTimeout(), defaults.failClosedRetryAfter(),
                defaults.defaultPolicy(), new RateLimitProperties.CircuitBreaker(100, 1000, 1000,
                        Duration.ofSeconds(1), 1));
        instanceA = new TokenBucketRateLimiter(redis, settings);
        instanceB = new TokenBucketRateLimiter(new ReactiveStringRedisTemplate(secondConnection), settings);
    }

    private static LettuceConnectionFactory connect() {
        LettuceConnectionFactory factory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        factory.afterPropertiesSet();
        if (!factory.isRunning()) {
            factory.start();
        }
        return factory;
    }

    @AfterAll
    static void stopRedis() {
        firstConnection.destroy();
        secondConnection.destroy();
        REDIS.stop();
    }

    @BeforeEach
    void freshKey() {
        key = RateLimitPolicies.KEY_PREFIX + "test:" + UUID.randomUUID();
    }

    private static TokenBucketPolicy policy(int capacity, int replenishTokens, int periodSeconds) {
        return new TokenBucketPolicy(UUID.randomUUID(), Scope.CLIENT, capacity, replenishTokens, periodSeconds);
    }

    private RateLimitDecision at(long now, TokenBucketPolicy policy) {
        return at(instanceA, now, policy);
    }

    private RateLimitDecision at(TokenBucketRateLimiter limiter, long now, TokenBucketPolicy policy) {
        return limiter.tryConsume(key, policy, Long.toString(now)).block(Duration.ofSeconds(15));
    }

    // ----- Consumption, full and empty buckets, exact boundaries -----

    @Test
    void aFullBucketAdmitsExactlyItsCapacityThenRejects() {
        TokenBucketPolicy policy = policy(5, 1, 60);

        for (int remaining = 4; remaining >= 0; remaining--) {
            RateLimitDecision decision = at(T, policy);
            assertThat(decision.allowed()).isTrue();
            assertThat(decision.remaining()).isEqualTo(remaining);
            assertThat(decision.limit()).isEqualTo(5);
            // (5 - remaining) tokens are missing, each takes 60 s to come back.
            assertThat(decision.resetMs()).isEqualTo((5 - remaining) * 60_000L);
        }
        RateLimitDecision rejected = at(T, policy);
        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.remaining()).isZero();
        assertThat(rejected.retryAfterMs()).isEqualTo(60_000);
        assertThat(rejected.resetMs()).isEqualTo(300_000);
    }

    @Test
    void anEmptyBucketRefillsAtExactlyTheConfiguredRate() {
        TokenBucketPolicy policy = policy(3, 5, 60); // one token every 12 s
        for (int i = 0; i < 3; i++) {
            assertThat(at(T, policy).allowed()).isTrue();
        }

        RateLimitDecision justBefore = at(T + 11_999, policy);
        assertThat(justBefore.allowed()).isFalse();
        assertThat(justBefore.retryAfterMs()).isEqualTo(1);

        RateLimitDecision exactly = at(T + 12_000, policy);
        assertThat(exactly.allowed()).isTrue();
        assertThat(exactly.remaining()).isZero();
        assertThat(at(T + 12_000, policy).allowed()).isFalse();

        // After 24 s more, two tokens: exactly two requests pass.
        assertThat(at(T + 36_000, policy).allowed()).isTrue();
        assertThat(at(T + 36_000, policy).allowed()).isTrue();
        assertThat(at(T + 36_000, policy).allowed()).isFalse();
    }

    @Test
    void refillNeverExceedsTheCapacity() {
        TokenBucketPolicy policy = policy(4, 100, 1);
        at(T, policy);

        RateLimitDecision afterLongIdle = at(T + 3_600_000, policy);

        assertThat(afterLongIdle.allowed()).isTrue();
        assertThat(afterLongIdle.remaining()).isEqualTo(3);
    }

    @Test
    void retryAfterIsExactForFractionalRefillRates() {
        TokenBucketPolicy policy = policy(1, 3, 10); // one token every 3333.33 ms
        assertThat(at(T, policy).allowed()).isTrue();

        RateLimitDecision rejected = at(T, policy);
        assertThat(rejected.retryAfterMs()).isEqualTo(3_334);
        assertThat(at(T + 3_333, policy).allowed()).isFalse();
        assertThat(at(T + 3_334, policy).allowed()).isTrue();
    }

    // ----- Concurrency and instances -----

    @Test
    void concurrentRequestsFromTwoInstancesAdmitExactlyTheCapacity() throws Exception {
        TokenBucketPolicy policy = policy(100, 1, 3_600);

        int allowed = concurrently(300, i -> (i % 2 == 0 ? instanceA : instanceB)
                .tryConsume(key, policy, Long.toString(T)).block(Duration.ofSeconds(30)).allowed());

        assertThat(allowed).isEqualTo(100);
        // Later, at the same frozen time, still nothing.
        assertThat(at(instanceB, T, policy).allowed()).isFalse();
    }

    @Test
    void concurrentRequestsWithRedisServerTimeAdmitExactlyTheCapacityWhenRefillIsSlow() throws Exception {
        // One token per hour: the test takes seconds, so no token can be added during it.
        TokenBucketPolicy policy = policy(50, 1, 3_600);

        int allowed = concurrently(150, i -> (i % 2 == 0 ? instanceA : instanceB)
                .tryConsume(key, policy).block(Duration.ofSeconds(30)).allowed());

        assertThat(allowed).isEqualTo(50);
    }

    @Test
    void withRedisServerTimeTheRefillStaysWithinItsBound() throws Exception {
        TokenBucketPolicy policy = policy(20, 100, 1); // 100 tokens per second
        long before = redisTimeMillis();

        int allowed = concurrently(400, i -> instanceA.tryConsume(key, policy).block(Duration.ofSeconds(30))
                .allowed());

        long elapsed = redisTimeMillis() - before;
        // At least the burst; at most the burst plus what can have been refilled meanwhile (section 5.7, T3).
        assertThat(allowed).isBetween(20, 20 + (int) (elapsed * 100 / 1000) + 1);
    }

    private interface Attempt {
        boolean allowed(int index);
    }

    private static int concurrently(int requests, Attempt attempt) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < requests; i++) {
                int index = i;
                results.add(pool.submit(() -> {
                    start.await();
                    return attempt.allowed(index);
                }));
            }
            start.countDown();
            int allowed = 0;
            for (Future<Boolean> result : results) {
                if (result.get()) {
                    allowed++;
                }
            }
            return allowed;
        }
    }

    // ----- Clock moving backwards, capacity changes -----

    @Test
    void aClockThatGoesBackNeverCountsRefillTimeTwice() {
        TokenBucketPolicy policy = policy(2, 1, 1); // one token per second
        at(T, policy);
        at(T, policy);

        // The clock steps back 500 ms: no refill, and the stored time is not moved back.
        assertThat(at(T - 500, policy).allowed()).isFalse();
        // Half a second after the original time only half a token has accrued; counting from T - 500 would give one.
        RateLimitDecision halfway = at(T + 500, policy);
        assertThat(halfway.allowed()).isFalse();
        assertThat(halfway.retryAfterMs()).isEqualTo(500);
        assertThat(at(T + 1_000, policy).allowed()).isTrue();
    }

    @Test
    void aClockThatGoesBackFurtherThanAFullRefillRestartsTimingWithoutGrantingTokens() {
        TokenBucketPolicy policy = policy(2, 1, 1); // full refill takes 2 s
        at(T, policy);
        at(T, policy);

        // Ten seconds back: timing restarts at the new time, the bucket stays empty.
        RateLimitDecision afterJump = at(T - 10_000, policy);
        assertThat(afterJump.allowed()).isFalse();
        assertThat(afterJump.remaining()).isZero();
        // Refill continues from there at the normal rate instead of stalling for ten seconds.
        assertThat(at(T - 9_000, policy).allowed()).isTrue();
        assertThat(at(T - 9_000, policy).allowed()).isFalse();
    }

    @Test
    void aLoweredCapacityClampsTheStoredTokens() {
        at(T, policy(10, 1, 60)); // 9 left

        RateLimitDecision lowered = at(T, policy(3, 1, 60));

        assertThat(lowered.allowed()).isTrue();
        assertThat(lowered.remaining()).isEqualTo(2);
    }

    // ----- Redis state, expiry and round trips -----

    @Test
    void stateIsTwoIntegerFieldsAndExpiresWhenTheBucketWouldBeFull() {
        at(T, policy(5, 1, 60)); // a full refill takes 300 s

        assertThat(redis.opsForHash().get(key, "t").block()).isEqualTo("4000");
        assertThat(redis.opsForHash().get(key, "ts").block()).isEqualTo(Long.toString(T));
        Long ttl = redis.getExpire(key).map(Duration::toMillis).block();
        assertThat(ttl).isBetween(295_000L, 301_000L);
    }

    @Test
    void eachDecisionIsOneEvalshaRoundTrip() {
        TokenBucketPolicy policy = policy(1_000, 1, 60);
        at(T, policy); // loads the script into Redis if needed
        redis.execute(connection -> connection.serverCommands().resetConfigStats()).blockLast();

        for (int i = 0; i < 25; i++) {
            at(T, policy);
        }

        Properties stats = redis.execute(connection -> connection.serverCommands().info("commandstats"))
                .blockFirst();
        assertThat(stats.getProperty("cmdstat_evalsha")).startsWith("calls=25,");
        assertThat(stats.getProperty("cmdstat_eval")).isNull();
        assertThat(stats.getProperty("cmdstat_hmget")).startsWith("calls=25,");
    }

    // ----- Invalid configurations -----

    @Test
    void invalidArgumentsAreRefusedByTheScriptItself() {
        assertThatThrownBy(() -> raw("0", "1", "60000", "1", "")).hasStackTraceContaining("invalid token bucket");
        assertThatThrownBy(() -> raw("100001", "1", "60000", "1", "")).hasStackTraceContaining("invalid token bucket");
        assertThatThrownBy(() -> raw("5", "1", "999", "1", "")).hasStackTraceContaining("invalid token bucket");
        assertThatThrownBy(() -> raw("5", "1", "60000", "6", "")).hasStackTraceContaining("invalid token bucket");
        assertThatThrownBy(() -> raw("5", "x", "60000", "1", "")).hasStackTraceContaining("invalid token bucket");
        assertThatThrownBy(() -> raw("5", "1", "60000", "1", "-1")).hasStackTraceContaining("invalid token bucket");
        assertThatThrownBy(() -> raw("5", "1.5", "60000", "1", "")).hasStackTraceContaining("invalid token bucket");
        assertThat(redis.hasKey(key).block()).isFalse();
    }

    @Test
    void aCorruptedBucketIsTreatedAsFull() {
        redis.opsForHash().put(key, "t", "garbage").block();

        RateLimitDecision decision = at(T, policy(5, 1, 60));

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.remaining()).isEqualTo(4);
    }

    private List<?> raw(String... args) {
        return redis.execute(TokenBucketRateLimiter.SCRIPT, List.of(key), List.of(args)).collectList()
                .block(Duration.ofSeconds(5));
    }

    // ----- Reference model -----

    @Test
    void randomSequencesMatchTheReferenceModelExactly() {
        Random random = new Random(20261222L);
        int sequences = 0;
        while (sequences < 25) {
            int capacity = 1 + random.nextInt(200);
            int replenish = 1 + random.nextInt(50);
            int period = 1 + random.nextInt(600);
            if ((long) capacity * period * 1000 / replenish < 120_000) {
                continue; // keep the bucket from expiring in real time during the run
            }
            sequences++;
            key = RateLimitPolicies.KEY_PREFIX + "model:" + UUID.randomUUID();
            TokenBucketPolicy policy = policy(capacity, replenish, period);
            TokenBucketModel model = new TokenBucketModel(capacity, replenish, period * 1000L);
            long now = T;
            for (int step = 0; step < 120; step++) {
                int jump = random.nextInt(10);
                if (jump < 6) {
                    now += random.nextInt(period * 1000 / Math.max(1, capacity) + 2);
                } else if (jump < 9) {
                    now += 0;
                } else {
                    now -= random.nextInt(2_000); // occasional clock steps backwards
                }
                RateLimitDecision actual = at(now, policy);
                long[] expected = model.consume(now);
                assertThat(new long[] {actual.allowed() ? 1 : 0, actual.remaining(), actual.retryAfterMs(),
                        actual.resetMs()})
                        .as("policy C=%d R=%d P=%ds, step %d at %d", capacity, replenish, period, step, now)
                        .containsExactly(expected);
            }
        }
    }

    private static long redisTimeMillis() {
        return redis.execute(connection -> connection.serverCommands().time()).blockFirst();
    }
}
