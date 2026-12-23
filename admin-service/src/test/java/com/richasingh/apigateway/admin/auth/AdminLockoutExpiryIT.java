package com.richasingh.apigateway.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.admin.adminuser.AdminRole;
import com.richasingh.apigateway.admin.adminuser.AdminUser;
import com.richasingh.apigateway.admin.adminuser.AdminUserRepository;
import com.richasingh.apigateway.admin.support.AdminHttpClient;
import com.richasingh.apigateway.admin.support.PostgresContainerConfiguration;
import com.richasingh.apigateway.admin.support.RedisContainerConfiguration;
import com.richasingh.apigateway.admin.support.SecurityTestConfiguration;
import com.richasingh.apigateway.admin.support.TestSecrets;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import tools.jackson.databind.json.JsonMapper;

/**
 * Lockout and failure-window expiry end to end, with both shortened to 2 seconds (production: 15 minutes).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "admin.security.lockout.lockout-duration=2s",
        "admin.security.lockout.failure-window=2s"
})
@Import({PostgresContainerConfiguration.class, RedisContainerConfiguration.class, SecurityTestConfiguration.class})
class AdminLockoutExpiryIT {

    @LocalServerPort
    private int port;

    @Autowired private AdminUserRepository adminUsers;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private StringRedisTemplate redis;
    @Autowired private JsonMapper json;

    private AdminHttpClient client;

    @BeforeEach
    void setUp() {
        client = new AdminHttpClient(port, json);
    }

    @Test
    void lockedAccountCanLogInAgainOnceTheLockoutEnds() throws InterruptedException {
        String username = TestSecrets.username("expiry");
        String password = TestSecrets.password();
        adminUsers.saveAndFlush(new AdminUser(username, passwordEncoder.encode(password), AdminRole.ADMIN));

        HttpResponse<String> last = null;
        for (int i = 0; i < 5; i++) {
            last = client.login(username, "wrong-password-" + i);
        }
        assertThat(last.statusCode()).isEqualTo(429);
        assertThat(last.headers().firstValue("Retry-After")).hasValue("2");
        assertThat(client.login(username, password).statusCode()).isEqualTo(429);

        awaitKeyGone(username);

        assertThat(client.login(username, password).statusCode()).isEqualTo(200);
        AdminUser afterLogin = adminUsers.findByUsername(username).orElseThrow();
        assertThat(afterLogin.getLockedUntil()).isNull();
        assertThat(afterLogin.getFailedLoginAttempts()).isZero();
    }

    @Test
    void failuresAreForgottenAfterTheFailureWindow() throws InterruptedException {
        String username = TestSecrets.username("window");
        adminUsers.saveAndFlush(new AdminUser(username, passwordEncoder.encode(TestSecrets.password()), AdminRole.ADMIN));
        for (int i = 0; i < 4; i++) {
            assertThat(client.login(username, "wrong-password-" + i).statusCode()).isEqualTo(401);
        }

        awaitKeyGone(username);

        // Without the window expiry this 5th failure would lock the account.
        assertThat(client.login(username, "wrong-password-again").statusCode()).isEqualTo(401);
        assertThat(redis.opsForValue().get(LoginAttemptService.key(username))).isEqualTo("1");
    }

    private void awaitKeyGone(String username) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (Boolean.TRUE.equals(redis.hasKey(LoginAttemptService.key(username)))) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("login counter did not expire");
            }
            Thread.sleep(100);
        }
    }
}
