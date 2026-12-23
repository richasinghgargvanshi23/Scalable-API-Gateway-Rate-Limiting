package com.richasingh.apigateway.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.richasingh.apigateway.admin.support.ContainerImages;
import com.richasingh.apigateway.admin.support.TestSecurityProperties;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * The per-IP login throttle ({@code scripts/admin_login_ip_limit.lua}) run directly against Redis 8.
 */
@Testcontainers
class LoginRateLimiterIT {

    @Container
    private static final GenericContainer<?> REDIS =
            new GenericContainer<>(ContainerImages.REDIS).withExposedPorts(ContainerImages.REDIS_PORT);

    private static LettuceConnectionFactory connectionFactory;
    private static StringRedisTemplate redis;

    @BeforeAll
    static void connect() {
        connectionFactory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(ContainerImages.REDIS_PORT)));
        connectionFactory.afterPropertiesSet();
        redis = new StringRedisTemplate(connectionFactory);
    }

    @AfterAll
    static void disconnect() {
        connectionFactory.destroy();
    }

    @Test
    void allowsTheLimitThenRejectsWithRetryAfterWithinTheWindow() {
        LoginRateLimiter limiter = limiter(3, Duration.ofSeconds(60));

        for (int i = 0; i < 3; i++) {
            limiter.check("10.20.0.1");
        }
        assertThatThrownBy(() -> limiter.check("10.20.0.1"))
                .isInstanceOfSatisfying(LoginRateLimitedException.class, ex -> assertThat(ex.getRetryAfter())
                        .isPositive().isLessThanOrEqualTo(Duration.ofSeconds(60)));

        // Another client is not affected.
        limiter.check("10.20.0.2");
        Long ttl = redis.getExpire(LoginRateLimiter.key("10.20.0.1"), TimeUnit.MILLISECONDS);
        assertThat(ttl).isBetween(1L, 60_000L);
    }

    @Test
    void equivalentAddressSpellingsShareOneCounter() {
        LoginRateLimiter limiter = limiter(2, Duration.ofSeconds(60));

        limiter.check("10.30.0.1");
        limiter.check("::ffff:10.30.0.1");
        assertThatThrownBy(() -> limiter.check("010.030.000.001")).isInstanceOf(LoginRateLimitedException.class);

        limiter.check("2001:db8:30::1");
        limiter.check("2001:DB8:30:0:ffff::2");
        assertThatThrownBy(() -> limiter.check("[2001:db8:30::3]")).isInstanceOf(LoginRateLimitedException.class);
    }

    @Test
    void windowExpiresAndRequestsAreAllowedAgain() throws InterruptedException {
        LoginRateLimiter limiter = limiter(1, Duration.ofSeconds(1));
        limiter.check("10.40.0.1");
        assertThatThrownBy(() -> limiter.check("10.40.0.1")).isInstanceOf(LoginRateLimitedException.class);

        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (Boolean.TRUE.equals(redis.hasKey(LoginRateLimiter.key("10.40.0.1")))) {
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(100);
        }

        limiter.check("10.40.0.1");
    }

    @Test
    void concurrentRequestsAreCountedAtomically() throws Exception {
        LoginRateLimiter limiter = limiter(10, Duration.ofSeconds(60));
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> futures = new ArrayList<>();

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 40; i++) {
                futures.add(executor.submit(() -> {
                    start.await();
                    try {
                        limiter.check("10.50.0.1");
                        return true;
                    } catch (LoginRateLimitedException ex) {
                        return false;
                    }
                }));
            }
            start.countDown();
            int allowed = 0;
            for (Future<Boolean> future : futures) {
                allowed += future.get(30, TimeUnit.SECONDS) ? 1 : 0;
            }
            assertThat(allowed).isEqualTo(10);
        }
        assertThat(redis.opsForValue().get(LoginRateLimiter.key("10.50.0.1"))).isEqualTo("40");
    }

    @Test
    void redisUnavailableFailsClosed() {
        LettuceConnectionFactory deadFactory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration("127.0.0.1", 1));
        deadFactory.afterPropertiesSet();
        try {
            LoginRateLimiter limiter = new LoginRateLimiter(new StringRedisTemplate(deadFactory),
                    TestSecurityProperties.defaults().build());

            assertThatThrownBy(() -> limiter.check("10.60.0.1")).isInstanceOf(LoginUnavailableException.class);
        } finally {
            deadFactory.destroy();
        }
    }

    private static LoginRateLimiter limiter(int maxRequests, Duration window) {
        return new LoginRateLimiter(redis, TestSecurityProperties.defaults().ipLimit(maxRequests, window).build());
    }
}
