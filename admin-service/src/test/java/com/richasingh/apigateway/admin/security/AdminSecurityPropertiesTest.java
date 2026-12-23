package com.richasingh.apigateway.admin.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.richasingh.apigateway.admin.support.TestSecrets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.util.unit.DataSize;

class AdminSecurityPropertiesTest {

    private static AdminSecurityProperties bind(Map<String, String> values) {
        return new Binder(new MapConfigurationPropertySource(values))
                .bind("admin.security", AdminSecurityProperties.class)
                .get();
    }

    @Test
    void defaultsMatchTheApprovedDesign() {
        AdminSecurityProperties properties = bind(Map.of("admin.security.jwt.secret", TestSecrets.jwtSecret()));

        assertThat(properties.jwt().ttl()).isEqualTo(Duration.ofMinutes(15));
        assertThat(properties.jwt().issuer()).isEqualTo("apigateway-admin-service");
        assertThat(properties.jwt().audience()).isEqualTo("apigateway-admin");
        assertThat(properties.lockout().maxAttempts()).isEqualTo(5);
        assertThat(properties.lockout().lockoutDuration()).isEqualTo(Duration.ofMinutes(15));
        assertThat(properties.lockout().failureWindow()).isEqualTo(Duration.ofMinutes(15));
        assertThat(properties.passwordHash().bcryptStrength()).isEqualTo(12);
        assertThat(properties.login().ipMaxRequests()).isEqualTo(20);
        assertThat(properties.login().ipWindow()).isEqualTo(Duration.ofMinutes(1));
        assertThat(properties.login().maxConcurrentPasswordChecks()).isZero();
        assertThat(properties.login().effectiveMaxConcurrentPasswordChecks())
                .isEqualTo(Runtime.getRuntime().availableProcessors());
        assertThat(properties.login().permitWait()).isEqualTo(Duration.ofMillis(200));
        assertThat(properties.login().capacityRetryAfter()).isEqualTo(Duration.ofSeconds(1));
        assertThat(properties.login().maxRequestSize()).isEqualTo(DataSize.ofKilobytes(2));
    }

    @Test
    void missingSecretFailsBindingAndNamesTheEnvironmentVariable() {
        assertThatThrownBy(() -> bind(Map.of("admin.security.lockout.max-attempts", "5")))
                .isInstanceOf(BindException.class)
                .rootCause()
                .hasMessageContaining("ADMIN_JWT_SECRET");
    }

    @Test
    void blankSecretIsRejected() {
        assertThatIllegalArgumentException().isThrownBy(() -> jwt("   "))
                .withMessageContaining("ADMIN_JWT_SECRET");
    }

    @Test
    void secretMustBeStandardBase64AndTheMessageNeverContainsIt() {
        String notBase64 = "this is not base64 but it is long enough!!";
        String urlSafe = Base64.getUrlEncoder().encodeToString(new byte[] {(byte) 0xfb, (byte) 0xff}).repeat(16);

        assertThatIllegalArgumentException().isThrownBy(() -> jwt(notBase64))
                .withMessage("admin.security.jwt.secret (ADMIN_JWT_SECRET) must be standard Base64-encoded");
        assertThatIllegalArgumentException().isThrownBy(() -> jwt(urlSafe))
                .withMessageNotContaining(urlSafe)
                .withMessageContaining("Base64");
    }

    @Test
    void secretMustDecodeToAtLeast32Bytes() {
        assertThatIllegalArgumentException().isThrownBy(() -> jwt(TestSecrets.jwtSecretOfBytes(31)))
                .withMessageContaining("must decode to at least 32 bytes");
        assertThat(jwt(TestSecrets.jwtSecretOfBytes(32)).secretBytes()).hasSize(32);
        // 32 ASCII characters are valid Base64 but decode to only 24 bytes.
        assertThatIllegalArgumentException().isThrownBy(() -> jwt("a".repeat(32)))
                .withMessageContaining("at least 32 bytes");
    }

    @Test
    void whitespaceSuchAsATrailingNewlineIsIgnored() {
        String secret = TestSecrets.jwtSecretOfBytes(48);

        assertThat(jwt(secret + "\n").secretBytes()).isEqualTo(Base64.getDecoder().decode(secret));
    }

    @Test
    void secretBytesReturnsACopy() {
        AdminSecurityProperties.Jwt jwt = jwt(TestSecrets.jwtSecret());
        byte[] first = jwt.secretBytes();
        first[0] ^= 1;

        assertThat(jwt.secretBytes()).isNotEqualTo(first);
    }

    @Test
    void toStringNeverContainsTheSecret() {
        String secret = TestSecrets.jwtSecret();

        assertThat(jwt(secret).toString()).doesNotContain(secret).contains("secret=****");
    }

    @Test
    void invalidLockoutAndHashSettingsAreRejected() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new AdminSecurityProperties.Lockout(0, Duration.ofMinutes(1), Duration.ofMinutes(1)));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new AdminSecurityProperties.Lockout(5, Duration.ZERO, Duration.ofMinutes(1)));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new AdminSecurityProperties.Lockout(5, Duration.ofMinutes(1), Duration.ofSeconds(-1)));
        assertThatIllegalArgumentException().isThrownBy(() -> new AdminSecurityProperties.PasswordHash(3));
        assertThatIllegalArgumentException().isThrownBy(() -> new AdminSecurityProperties.PasswordHash(32));
    }

    @Test
    void invalidLoginSettingsAreRejected() {
        Duration minute = Duration.ofMinutes(1);
        DataSize twoKb = DataSize.ofKilobytes(2);
        assertThatIllegalArgumentException().isThrownBy(() -> new AdminSecurityProperties.Login(
                0, minute, 0, Duration.ZERO, Duration.ofSeconds(1), twoKb));
        assertThatIllegalArgumentException().isThrownBy(() -> new AdminSecurityProperties.Login(
                20, Duration.ZERO, 0, Duration.ZERO, Duration.ofSeconds(1), twoKb));
        assertThatIllegalArgumentException().isThrownBy(() -> new AdminSecurityProperties.Login(
                20, minute, -1, Duration.ZERO, Duration.ofSeconds(1), twoKb));
        assertThatIllegalArgumentException().isThrownBy(() -> new AdminSecurityProperties.Login(
                20, minute, 0, Duration.ofMillis(-1), Duration.ofSeconds(1), twoKb));
        assertThatIllegalArgumentException().isThrownBy(() -> new AdminSecurityProperties.Login(
                20, minute, 0, Duration.ZERO, Duration.ofSeconds(1), DataSize.ofBytes(100)));
        assertThat(new AdminSecurityProperties.Login(20, minute, 3, Duration.ZERO, Duration.ofSeconds(1), twoKb)
                .effectiveMaxConcurrentPasswordChecks()).isEqualTo(3);
    }

    private static AdminSecurityProperties.Jwt jwt(String secret) {
        return new AdminSecurityProperties.Jwt(secret, "issuer", "audience", Duration.ofMinutes(15), Duration.ZERO);
    }
}
