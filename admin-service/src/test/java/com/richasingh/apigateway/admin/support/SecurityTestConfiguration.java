package com.richasingh.apigateway.admin.support;

import com.richasingh.apigateway.admin.adminuser.BootstrapAdminInitializer;
import com.richasingh.apigateway.admin.shared.config.EnvironmentVariables;
import java.util.Optional;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistrar;

/**
 * Security settings for full-application integration tests, all generated at runtime:
 *
 * <ul>
 *   <li>a random JWT signing secret, a random API key pepper and a random management token, with the management
 *       server on a random port ({@code @LocalManagementPort});</li>
 *   <li>SSRF settings that allow {@code http://} and the private range {@link #TEST_BACKEND_CIDR};</li>
 *   <li>BCrypt strength 4 (the minimum) so tests run fast; production uses 12;</li>
 *   <li>a per-IP login limit high enough that tests (which all connect from 127.0.0.1) are never throttled,
 *       and 32 password-check slots, so the limits are only exercised by the tests written for them;</li>
 *   <li>random bootstrap administrator credentials, supplied through a test {@link EnvironmentVariables}
 *       instead of the real process environment.</li>
 * </ul>
 */
@TestConfiguration(proxyBeanMethods = false)
public class SecurityTestConfiguration {

    /** Private range that backend services may use in tests ({@code apigw.ssrf.allowed-cidrs}). */
    public static final String TEST_BACKEND_CIDR = "10.20.0.0/16";

    /** The credentials the bootstrap administrator is created with. */
    public record BootstrapCredentials(String username, String password) {

        @Override
        public String toString() {
            return "BootstrapCredentials[username=" + username + ", password=****]";
        }
    }

    @Bean
    BootstrapCredentials bootstrapCredentials() {
        return new BootstrapCredentials(TestSecrets.username("admin"), TestSecrets.password());
    }

    @Bean
    @Primary
    EnvironmentVariables testEnvironmentVariables(BootstrapCredentials credentials) {
        return name -> switch (name) {
            case BootstrapAdminInitializer.USERNAME_VARIABLE -> Optional.of(credentials.username());
            case BootstrapAdminInitializer.PASSWORD_VARIABLE -> Optional.of(credentials.password());
            default -> Optional.empty();
        };
    }

    @Bean
    static DynamicPropertyRegistrar adminSecurityTestProperties() {
        String jwtSecret = TestSecrets.jwtSecret();
        String apiKeyPepper = TestSecrets.apiKeyPepper();
        String managementToken = TestSecrets.managementToken();
        return registry -> {
            registry.add("admin.security.jwt.secret", () -> jwtSecret);
            registry.add("admin.api-keys.pepper", () -> apiKeyPepper);
            registry.add("admin.management.token", () -> managementToken);
            registry.add("management.server.port", () -> 0);
            // Backends in tests use IP literals (no DNS): public documentation ranges, or this private range.
            registry.add("apigw.ssrf.allow-http", () -> true);
            registry.add("apigw.ssrf.allowed-cidrs", () -> TEST_BACKEND_CIDR);
            registry.add("admin.security.password-hash.bcrypt-strength", () -> 4);
            registry.add("admin.security.login.ip-max-requests", () -> 1_000_000);
            registry.add("admin.security.login.max-concurrent-password-checks", () -> 32);
        };
    }
}
