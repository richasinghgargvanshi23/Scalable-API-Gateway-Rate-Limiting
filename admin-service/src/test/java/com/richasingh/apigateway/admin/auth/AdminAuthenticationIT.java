package com.richasingh.apigateway.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.admin.adminuser.AdminRole;
import com.richasingh.apigateway.admin.adminuser.AdminUser;
import com.richasingh.apigateway.admin.adminuser.AdminUserRepository;
import com.richasingh.apigateway.admin.auth.LoginAttemptService.Reservation;
import com.richasingh.apigateway.admin.auth.LoginAttemptService.ReservationStatus;
import com.richasingh.apigateway.admin.security.AdminSecurityProperties;
import com.richasingh.apigateway.admin.support.AdminHttpClient;
import com.richasingh.apigateway.admin.support.PostgresContainerConfiguration;
import com.richasingh.apigateway.admin.support.RedisContainerConfiguration;
import com.richasingh.apigateway.admin.support.SecurityTestConfiguration;
import com.richasingh.apigateway.admin.support.SecurityTestConfiguration.BootstrapCredentials;
import com.richasingh.apigateway.admin.support.TestSecrets;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Admin login end to end: real HTTP, PostgreSQL 18.7, Redis 8.10.5, BCrypt and JWT.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresContainerConfiguration.class, RedisContainerConfiguration.class, SecurityTestConfiguration.class,
        AdminAuthenticationIT.CoordinationConfiguration.class})
@ExtendWith(OutputCaptureExtension.class)
class AdminAuthenticationIT {

    private static final int CONCURRENT_REQUESTS = 20;

    @LocalServerPort
    private int port;

    @Autowired private BootstrapCredentials bootstrap;
    @Autowired private AdminUserRepository adminUsers;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private StringRedisTemplate redis;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JsonMapper json;
    @Autowired private AdminSecurityProperties properties;
    @Autowired private CoordinatedLoginAttemptService attempts;
    @Autowired private CountingPasswordEncoder countingEncoder;
    @Autowired private PasswordCheckLimiter passwordCheckLimiter;

    private AdminHttpClient client;

    @BeforeEach
    void setUp() {
        client = new AdminHttpClient(port, json);
        attempts.clearObservations();
        countingEncoder.reset();
    }

    @Test
    void bootstrapAdministratorLogsInAndTheTokenAuthenticatesMe() {
        HttpResponse<String> login = client.login(bootstrap.username(), bootstrap.password());

        assertThat(login.statusCode()).isEqualTo(200);
        assertThat(login.headers().firstValue("Cache-Control")).hasValue("no-store");
        JsonNode token = client.body(login);
        assertThat(token.get("tokenType").asString()).isEqualTo("Bearer");
        assertThat(token.get("expiresIn").asLong()).isEqualTo(900);

        HttpResponse<String> me = client.get("/api/v1/auth/me", token.get("accessToken").asString());
        assertThat(me.statusCode()).isEqualTo(200);
        JsonNode identity = client.body(me);
        assertThat(identity.get("username").asString()).isEqualTo(bootstrap.username());
        assertThat(identity.get("roles").get(0).asString()).isEqualTo("ADMIN");
        assertThat(adminUsers.findByUsername(bootstrap.username()).orElseThrow().getLastLoginAt()).isNotNull();
    }

    @Test
    void usernameIsCaseInsensitive() {
        TestAdmin admin = createAdmin(AdminRole.VIEWER);

        HttpResponse<String> login = client.login("  " + admin.username().toUpperCase() + " ", admin.password());

        assertThat(login.statusCode()).isEqualTo(200);
        String accessToken = client.body(login).get("accessToken").asString();
        assertThat(client.body(client.get("/api/v1/auth/me", accessToken)).get("roles").get(0).asString())
                .isEqualTo("VIEWER");
    }

    @Test
    void successfulLoginClearsEarlierFailures() {
        TestAdmin admin = createAdmin(AdminRole.ADMIN);
        client.login(admin.username(), "wrong-password-1");
        client.login(admin.username(), "wrong-password-2");
        assertThat(counter(admin.username())).isEqualTo("2");

        assertThat(client.login(admin.username(), admin.password()).statusCode()).isEqualTo(200);

        assertThat(redis.hasKey(LoginAttemptService.key(admin.username()))).isFalse();
    }

    /**
     * Four wrong passwords, then the correct one. The 5th reservation is the last one (it starts the Redis lockout),
     * but because the password is correct the login succeeds, the counter is deleted and no lockout is recorded.
     */
    @Test
    void correctPasswordOnTheFifthAttemptSucceedsAndClearsTheLockout() {
        TestAdmin admin = createAdmin(AdminRole.ADMIN);
        for (int i = 1; i <= 4; i++) {
            assertThat(client.login(admin.username(), "wrong-password-" + i).statusCode()).isEqualTo(401);
        }
        assertThat(counter(admin.username())).isEqualTo("4");

        HttpResponse<String> fifth = client.login(admin.username(), admin.password());

        assertThat(fifth.statusCode()).isEqualTo(200);
        assertThat(client.body(fifth).get("accessToken").asString()).isNotBlank();
        assertThat(attempts.reservations()).extracting(Reservation::status)
                .endsWith(ReservationStatus.RESERVED_LAST);
        assertThat(redis.hasKey(LoginAttemptService.key(admin.username()))).isFalse();
        AdminUser stored = adminUsers.findByUsername(admin.username()).orElseThrow();
        assertThat(stored.getFailedLoginAttempts()).isZero();
        assertThat(stored.getLockedUntil()).isNull();
        assertThat(stored.getLastLoginAt()).isNotNull();

        // Not locked afterwards: the next wrong password is attempt 1 again.
        assertThat(client.login(admin.username(), "wrong-password-6").statusCode()).isEqualTo(401);
        assertThat(counter(admin.username())).isEqualTo("1");
    }

    @Test
    void unknownUserDisabledAccountAndWrongPasswordLookIdentical() {
        TestAdmin admin = createAdmin(AdminRole.ADMIN);
        TestAdmin disabled = createAdmin(AdminRole.ADMIN);
        jdbc.update("UPDATE admin_users SET enabled = FALSE WHERE username = ?", disabled.username());
        String unknownName = TestSecrets.username("ghost");

        HttpResponse<String> unknown = client.login(unknownName, "some-password-value");
        HttpResponse<String> wrong = client.login(admin.username(), "some-password-value");
        HttpResponse<String> disabledResponse = client.login(disabled.username(), disabled.password());

        assertThat(List.of(unknown.statusCode(), wrong.statusCode(), disabledResponse.statusCode()))
                .containsOnly(401);
        assertThat(detail(unknown)).isEqualTo(detail(wrong)).isEqualTo(detail(disabledResponse))
                .isEqualTo("Invalid username or password");
        // Unknown usernames are counted too, so lockout behaviour does not reveal which accounts exist.
        assertThat(counter(unknownName)).isEqualTo("1");
    }

    @Test
    void fiveFailuresLockTheAccountAndLaterAttemptsNeitherCountNorExtendTheLock() {
        TestAdmin admin = createAdmin(AdminRole.ADMIN);
        String key = LoginAttemptService.key(admin.username());

        List<Integer> statuses = new ArrayList<>();
        HttpResponse<String> fifth = null;
        for (int i = 1; i <= 5; i++) {
            HttpResponse<String> response = client.login(admin.username(), "wrong-password-" + i);
            statuses.add(response.statusCode());
            fifth = response;
        }
        assertThat(statuses).containsExactly(401, 401, 401, 401, 429);
        assertThat(Long.parseLong(fifth.headers().firstValue("Retry-After").orElseThrow())).isBetween(890L, 900L);

        AdminUser locked = adminUsers.findByUsername(admin.username()).orElseThrow();
        assertThat(locked.getFailedLoginAttempts()).isEqualTo(5);
        assertThat(locked.getLockedUntil()).isBetween(Instant.now().plus(Duration.ofMinutes(14)),
                Instant.now().plus(Duration.ofMinutes(15)));
        Instant lockedUntil = locked.getLockedUntil();
        long ttlAtLock = redis.getExpire(key, TimeUnit.MILLISECONDS);
        attempts.clearObservations();
        countingEncoder.reset();

        HttpResponse<String> wrongWhileLocked = client.login(admin.username(), "wrong-password-6");
        HttpResponse<String> correctWhileLocked = client.login(admin.username(), admin.password());

        assertThat(wrongWhileLocked.statusCode()).isEqualTo(429);
        assertThat(correctWhileLocked.statusCode()).isEqualTo(429);
        assertThat(client.body(correctWhileLocked).has("accessToken")).isFalse();
        // Both reservations were refused: no password check, no increment, no extension.
        assertThat(attempts.reservations()).extracting(Reservation::status)
                .containsExactly(ReservationStatus.LOCKED, ReservationStatus.LOCKED);
        assertThat(countingEncoder.matchesCalls()).isZero();
        assertThat(counter(admin.username())).isEqualTo("5");
        assertThat(redis.getExpire(key, TimeUnit.MILLISECONDS)).isLessThanOrEqualTo(ttlAtLock);
        assertThat(adminUsers.findByUsername(admin.username()).orElseThrow().getLockedUntil()).isEqualTo(lockedUntil);
    }

    /**
     * 20 concurrent wrong-password logins for one account, coordinated so the result cannot depend on thread
     * scheduling.
     *
     * <p>The barrier holds every request just before its attempt reservation until all 20 have arrived, so all
     * 20 are in flight at the same time (each holding one of the 32 password-check slots). Redis runs the 20
     * reservation scripts one at a time, in any order: exactly 5 are granted (attempts 1-4 and the last one), the
     * other 15 are refused without incrementing anything. Only the 5 granted requests reach BCrypt. So in every
     * run: exactly 5 password checks, 4 x 401 (attempts 1-4), 16 x 429 (the last attempt plus 15 refused).
     */
    @Test
    void twentyConcurrentFailuresRunAtMostFivePasswordChecks() throws Exception {
        TestAdmin admin = createAdmin(AdminRole.ADMIN);
        countingEncoder.reset();
        List<HttpResponse<String>> responses = new ArrayList<>();

        attempts.holdBeforeReservation(CONCURRENT_REQUESTS);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (int i = 0; i < CONCURRENT_REQUESTS; i++) {
                String password = "wrong-password-" + i;
                futures.add(executor.submit(() -> client.login(admin.username(), password)));
            }
            for (Future<HttpResponse<String>> future : futures) {
                responses.add(future.get(90, TimeUnit.SECONDS));
            }
        } finally {
            attempts.release();
        }

        // Coordination held: all 20 requests reached the reservation together.
        List<Reservation> reservations = attempts.reservations();
        assertThat(reservations).hasSize(CONCURRENT_REQUESTS);
        assertThat(attempts.barrierArrivals()).isEqualTo(CONCURRENT_REQUESTS);

        // H1: the number of BCrypt checks is bounded by the threshold, not by the number of requests.
        assertThat(countingEncoder.matchesCalls()).isEqualTo(5);

        Map<ReservationStatus, Long> byStatus = reservations.stream()
                .collect(Collectors.groupingBy(Reservation::status, Collectors.counting()));
        assertThat(byStatus).containsExactlyInAnyOrderEntriesOf(Map.of(
                ReservationStatus.RESERVED, 4L, ReservationStatus.RESERVED_LAST, 1L, ReservationStatus.LOCKED, 15L));
        assertThat(reservations).filteredOn(r -> r.status() == ReservationStatus.RESERVED)
                .extracting(Reservation::attempt).containsExactlyInAnyOrder(1L, 2L, 3L, 4L);

        Map<Integer, Long> statusCounts = responses.stream()
                .collect(Collectors.groupingBy(HttpResponse::statusCode, Collectors.counting()));
        assertThat(statusCounts).containsExactlyInAnyOrderEntriesOf(Map.of(401, 4L, 429, 16L));

        // The counter never went above the threshold, and the lockout was recorded once, by the 5th failure.
        assertThat(counter(admin.username())).isEqualTo("5");
        AdminUser locked = adminUsers.findByUsername(admin.username()).orElseThrow();
        assertThat(locked.getFailedLoginAttempts()).isEqualTo(5);
        assertThat(locked.getLockedUntil()).isAfter(Instant.now().plus(Duration.ofMinutes(14)));

        assertThat(responses).filteredOn(r -> r.statusCode() == 429).allSatisfy(r ->
                assertThat(Long.parseLong(r.headers().firstValue("Retry-After").orElseThrow())).isBetween(1L, 900L));
        assertThat(responses).filteredOn(r -> r.statusCode() == 401)
                .allSatisfy(r -> assertThat(detail(r)).isEqualTo("Invalid username or password"));
        // Every password-check slot was given back.
        assertThat(passwordCheckLimiter.availablePermits()).isEqualTo(passwordCheckLimiter.maxPermits());
    }

    @Test
    void passwordOver72BytesIsRejectedAndNotCounted() {
        TestAdmin admin = createAdmin(AdminRole.ADMIN);

        HttpResponse<String> response = client.login(admin.username(), "\u20AC".repeat(25));

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(client.body(response).get("errors").get(0).get("field").asString()).isEqualTo("password");
        assertThat(redis.hasKey(LoginAttemptService.key(admin.username()))).isFalse();
    }

    @Test
    void declaredOversizedBodyIsRejectedWith413() {
        byte[] body = client.loginBody("someone", "x".repeat(72) + " ".repeat(3000));

        HttpResponse<String> response = client.postLogin(body, false);

        assertThat(response.statusCode()).isEqualTo(413);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                v -> assertThat(v).startsWith("application/problem+json"));
        assertThat(countingEncoder.matchesCalls()).isZero();
    }

    @Test
    void chunkedOversizedBodyIsRejectedWith413() {
        String username = TestSecrets.username("chunk");
        byte[] body = ("{\"username\":\"" + username + "\",\"password\":\"p\",\"pad\":\"" + "x".repeat(5000) + "\"}")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);

        HttpResponse<String> response = client.postLogin(body, true);

        assertThat(response.statusCode()).isEqualTo(413);
        assertThat(client.body(response).get("status").asInt()).isEqualTo(413);
        assertThat(redis.hasKey(LoginAttemptService.key(username))).isFalse();
        assertThat(countingEncoder.matchesCalls()).isZero();
    }

    @Test
    void smallChunkedBodyIsAccepted() {
        HttpResponse<String> response = client.postLogin(
                client.loginBody(bootstrap.username(), bootstrap.password()), true);

        assertThat(response.statusCode()).isEqualTo(200);
    }

    @Test
    void onlyLoginIsPublicAndNoActuatorIsServedOnTheApiPort() {
        // Actuator runs only on the management port (Phase 10): here it needs a token, and even an admin token
        // finds nothing.
        String adminToken = client.body(client.login(bootstrap.username(), bootstrap.password()))
                .get("accessToken").asString();
        for (String path : List.of("/actuator", "/actuator/health", "/actuator/health/liveness",
                "/actuator/health/readiness", "/actuator/health/db", "/actuator/health/redis",
                "/actuator/prometheus")) {
            assertThat(client.get(path, null).statusCode()).as(path).isEqualTo(401);
            assertThat(client.get(path, adminToken).statusCode()).as(path).isEqualTo(404);
        }
        assertThat(client.get("/v3/api-docs", null).statusCode()).isEqualTo(401);
        assertThat(client.get("/swagger-ui/index.html", null).statusCode()).isEqualTo(401);

        HttpResponse<String> me = client.get("/api/v1/auth/me", null);
        assertThat(me.statusCode()).isEqualTo(401);
        assertThat(me.headers().firstValue("WWW-Authenticate")).hasValueSatisfying(v -> assertThat(v).startsWith("Bearer"));
        assertThat(client.get("/api/v1/auth/me", "not-a-valid-token").statusCode()).isEqualTo(401);
    }

    @Test
    void logsNeverContainPasswordsTokensOrTheSigningSecret(CapturedOutput output) {
        TestAdmin admin = createAdmin(AdminRole.ADMIN);
        String wrongPassword = "wrong-" + TestSecrets.password();
        String tooLongPassword = "x".repeat(80);

        String accessToken = client.body(client.login(admin.username(), admin.password())).get("accessToken").asString();
        client.get("/api/v1/auth/me", accessToken);
        client.login(admin.username(), wrongPassword);
        client.login(admin.username(), tooLongPassword);
        client.login(bootstrap.username(), bootstrap.password());

        assertThat(output.getAll())
                .contains("Admin login succeeded")
                .contains("Admin login failed")
                .doesNotContain(admin.password())
                .doesNotContain(wrongPassword)
                .doesNotContain(tooLongPassword)
                .doesNotContain(bootstrap.password())
                .doesNotContain(accessToken)
                .doesNotContain(properties.jwt().secret())
                // L6: usernames appear only as HMAC identifiers.
                .contains(new com.richasingh.apigateway.admin.security.LogIdentifiers(properties)
                        .forUsername(admin.username()))
                .doesNotContain(admin.username())
                .doesNotContain(bootstrap.username());
    }

    private TestAdmin createAdmin(AdminRole role) {
        TestAdmin admin = new TestAdmin(TestSecrets.username("it"), TestSecrets.password());
        adminUsers.saveAndFlush(new AdminUser(admin.username(), passwordEncoder.encode(admin.password()), role));
        return admin;
    }

    private String counter(String username) {
        return redis.opsForValue().get(LoginAttemptService.key(username));
    }

    private String detail(HttpResponse<String> response) {
        return client.body(response).get("detail").asString();
    }

    private record TestAdmin(String username, String password) {
    }

    /**
     * The production {@link LoginAttemptService}, unchanged, plus two test hooks: it records what each reservation
     * returned, and when armed it holds every request just before its reservation at a barrier.
     */
    static class CoordinatedLoginAttemptService extends LoginAttemptService {

        private final Queue<Reservation> reservations = new ConcurrentLinkedQueue<>();
        private final AtomicInteger barrierArrivals = new AtomicInteger();
        private volatile CyclicBarrier barrier;

        CoordinatedLoginAttemptService(StringRedisTemplate redis, AdminSecurityProperties properties) {
            super(redis, properties);
        }

        @Override
        public Reservation reserve(String normalizedUsername) {
            awaitBarrier();
            Reservation reservation = super.reserve(normalizedUsername);
            reservations.add(reservation);
            return reservation;
        }

        void holdBeforeReservation(int parties) {
            barrierArrivals.set(0);
            barrier = new CyclicBarrier(parties);
        }

        void release() {
            barrier = null;
        }

        void clearObservations() {
            reservations.clear();
        }

        List<Reservation> reservations() {
            return List.copyOf(reservations);
        }

        int barrierArrivals() {
            return barrierArrivals.get();
        }

        private void awaitBarrier() {
            CyclicBarrier current = barrier;
            if (current == null) {
                return;
            }
            barrierArrivals.incrementAndGet();
            try {
                current.await(60, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted at the test barrier", ex);
            } catch (BrokenBarrierException | TimeoutException ex) {
                throw new IllegalStateException("test barrier failed: not all requests arrived", ex);
            }
        }
    }

    /** BCrypt (the configured strength) that counts password verifications. */
    static class CountingPasswordEncoder implements PasswordEncoder {

        private final PasswordEncoder delegate;
        private final AtomicInteger matchesCalls = new AtomicInteger();

        CountingPasswordEncoder(PasswordEncoder delegate) {
            this.delegate = delegate;
        }

        @Override
        public String encode(CharSequence rawPassword) {
            return delegate.encode(rawPassword);
        }

        @Override
        public boolean matches(CharSequence rawPassword, String encodedPassword) {
            matchesCalls.incrementAndGet();
            return delegate.matches(rawPassword, encodedPassword);
        }

        @Override
        public boolean upgradeEncoding(String encodedPassword) {
            return delegate.upgradeEncoding(encodedPassword);
        }

        int matchesCalls() {
            return matchesCalls.get();
        }

        void reset() {
            matchesCalls.set(0);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class CoordinationConfiguration {

        @Bean
        @Primary
        CoordinatedLoginAttemptService coordinatedLoginAttemptService(StringRedisTemplate redis,
                AdminSecurityProperties properties) {
            return new CoordinatedLoginAttemptService(redis, properties);
        }

        @Bean
        @Primary
        CountingPasswordEncoder countingPasswordEncoder(AdminSecurityProperties properties) {
            return new CountingPasswordEncoder(new BCryptPasswordEncoder(properties.passwordHash().bcryptStrength()));
        }
    }
}
