package com.richasingh.apigateway.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.admin.auth.LoginAttemptService.Reservation;
import com.richasingh.apigateway.admin.auth.LoginAttemptService.ReservationStatus;
import com.richasingh.apigateway.admin.support.ContainerImages;
import com.richasingh.apigateway.admin.support.TestSecrets;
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
 * The production Lua script ({@code scripts/admin_login_attempt.lua}) run directly against Redis 8.
 */
@Testcontainers
class LoginAttemptServiceIT {

    private static final Duration WINDOW = Duration.ofSeconds(60);
    private static final Duration LOCKOUT = Duration.ofSeconds(120);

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
    void reservationsStopAtTheThresholdAndTheLockIsNotExtended() {
        LoginAttemptService attempts = service(WINDOW, LOCKOUT);
        String username = TestSecrets.username("seq");

        List<Reservation> results = new ArrayList<>();
        List<Long> ttlAfterEach = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            results.add(attempts.reserve(username));
            ttlAfterEach.add(redis.getExpire(LoginAttemptService.key(username), TimeUnit.MILLISECONDS));
        }

        assertThat(results).extracting(Reservation::attempt).containsExactly(1L, 2L, 3L, 4L, 5L, 5L, 5L);
        assertThat(results).extracting(Reservation::status).containsExactly(
                ReservationStatus.RESERVED, ReservationStatus.RESERVED, ReservationStatus.RESERVED,
                ReservationStatus.RESERVED, ReservationStatus.RESERVED_LAST, ReservationStatus.LOCKED,
                ReservationStatus.LOCKED);
        assertThat(results).extracting(Reservation::granted)
                .containsExactly(true, true, true, true, true, false, false);
        assertThat(redis.opsForValue().get(LoginAttemptService.key(username))).isEqualTo("5");

        // Attempts 1-4 live within the failure window; the 5th switches to the (longer) lockout duration.
        assertThat(ttlAfterEach.subList(0, 4)).allSatisfy(ttl -> assertThat(ttl).isBetween(1L, WINDOW.toMillis()));
        assertThat(ttlAfterEach.get(4)).isGreaterThan(WINDOW.toMillis()).isLessThanOrEqualTo(LOCKOUT.toMillis());
        // Refused reservations 6 and 7 do not extend the lock: its remaining time only goes down.
        assertThat(ttlAfterEach.get(5)).isLessThanOrEqualTo(ttlAfterEach.get(4));
        assertThat(ttlAfterEach.get(6)).isLessThanOrEqualTo(ttlAfterEach.get(5));
        assertThat(results.get(6).remaining().toMillis()).isLessThanOrEqualTo(results.get(4).remaining().toMillis());
        assertThat(results.get(6).remaining()).isPositive();
    }

    @Test
    void resetAfterTheLastReservationEndsTheLockout() {
        LoginAttemptService attempts = service(WINDOW, LOCKOUT);
        String username = TestSecrets.username("last-ok");
        for (int i = 0; i < 4; i++) {
            attempts.reserve(username);
        }
        assertThat(attempts.reserve(username).status()).isEqualTo(ReservationStatus.RESERVED_LAST);

        // A correct password on the 5th attempt: the service deletes the counter.
        attempts.reset(username);

        assertThat(redis.hasKey(LoginAttemptService.key(username))).isFalse();
        Reservation next = attempts.reserve(username);
        assertThat(next.status()).isEqualTo(ReservationStatus.RESERVED);
        assertThat(next.attempt()).isEqualTo(1);
    }

    @Test
    void resetDeletesTheCounter() {
        LoginAttemptService attempts = service(WINDOW, LOCKOUT);
        String username = TestSecrets.username("reset");
        attempts.reserve(username);
        attempts.reserve(username);

        attempts.reset(username);

        assertThat(redis.hasKey(LoginAttemptService.key(username))).isFalse();
        assertThat(attempts.reserve(username).attempt()).isEqualTo(1);
    }

    @Test
    void lockExpiresAndReservationsStartAgain() throws InterruptedException {
        LoginAttemptService attempts = service(Duration.ofSeconds(1), Duration.ofSeconds(1));
        String username = TestSecrets.username("expiry");
        for (int i = 0; i < 5; i++) {
            attempts.reserve(username);
        }
        assertThat(attempts.reserve(username).granted()).isFalse();

        awaitKeyGone(username, Duration.ofSeconds(10));

        Reservation next = attempts.reserve(username);
        assertThat(next.attempt()).isEqualTo(1);
        assertThat(next.status()).isEqualTo(ReservationStatus.RESERVED);
    }

    /**
     * 50 simultaneous reservations for one username. Redis runs each script call on its own, so whatever order
     * they run in, exactly 5 are granted (attempts 1 to 5, each once) and the other 45 change nothing.
     */
    @Test
    void concurrentReservationsGrantExactlyTheThreshold() throws Exception {
        LoginAttemptService attempts = service(WINDOW, LOCKOUT);
        String username = TestSecrets.username("parallel");
        CountDownLatch start = new CountDownLatch(1);

        List<Reservation> results = new ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Reservation>> futures = new ArrayList<>();
            for (int i = 0; i < 50; i++) {
                futures.add(executor.submit(() -> {
                    start.await();
                    return attempts.reserve(username);
                }));
            }
            start.countDown();
            for (Future<Reservation> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
        }

        assertThat(results).filteredOn(Reservation::granted).hasSize(5);
        assertThat(results).filteredOn(r -> r.status() == ReservationStatus.RESERVED)
                .extracting(Reservation::attempt).containsExactlyInAnyOrder(1L, 2L, 3L, 4L);
        assertThat(results).filteredOn(r -> r.status() == ReservationStatus.RESERVED_LAST)
                .extracting(Reservation::attempt).containsExactly(5L);
        assertThat(results).filteredOn(r -> r.status() == ReservationStatus.LOCKED)
                .hasSize(45).allSatisfy(r -> assertThat(r.attempt()).isEqualTo(5));
        assertThat(redis.opsForValue().get(LoginAttemptService.key(username))).isEqualTo("5");
    }

    private static void awaitKeyGone(String username, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (Boolean.TRUE.equals(redis.hasKey(LoginAttemptService.key(username)))) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("lockout key did not expire within " + timeout);
            }
            Thread.sleep(100);
        }
    }

    private static LoginAttemptService service(Duration window, Duration lockout) {
        return new LoginAttemptService(redis, TestSecurityProperties.defaults().lockout(window, lockout).build());
    }
}
