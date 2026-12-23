package com.richasingh.apigateway.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.richasingh.apigateway.admin.adminuser.AdminRole;
import com.richasingh.apigateway.admin.adminuser.AdminUser;
import com.richasingh.apigateway.admin.security.AdminSecurityProperties;
import com.richasingh.apigateway.admin.security.JwtConfiguration;
import com.richasingh.apigateway.admin.support.TestSecrets;
import com.richasingh.apigateway.admin.support.TestSecurityProperties;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Token issue and validation with the real Nimbus encoder and decoder and a fixed clock.
 */
class JwtTokenServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    private static final UUID ADMIN_ID = UUID.fromString("3f1c1f3e-7b5c-4f0e-9d7a-2a4b6c8d0e1f");

    private final AdminSecurityProperties properties = properties(TestSecrets.jwtSecret());
    private final JwtTokenService tokens = new JwtTokenService(
            JwtConfiguration.encoder(properties.jwt()), properties, fixedClock(NOW));

    @Test
    void issuedTokenCarriesTheApprovedClaims() {
        JwtTokenService.IssuedToken token = tokens.issue(admin(AdminRole.ADMIN));

        Jwt jwt = decoderAt(NOW).decode(token.value());

        assertThat(jwt.getHeaders()).containsEntry("alg", "HS256").containsEntry("typ", "JWT");
        // getIssuer() converts to a URL; the issuer here is a plain name, so read the claim as text.
        assertThat(jwt.getClaimAsString("iss")).isEqualTo("apigateway-admin-service");
        assertThat(jwt.getAudience()).containsExactly("apigateway-admin");
        assertThat(jwt.getSubject()).isEqualTo(ADMIN_ID.toString());
        assertThat(jwt.getClaimAsString("username")).isEqualTo("richa");
        assertThat(jwt.getClaimAsStringList("roles")).containsExactly("ADMIN");
        assertThat(jwt.getIssuedAt()).isEqualTo(NOW);
        assertThat(jwt.getNotBefore()).isEqualTo(NOW);
        assertThat(jwt.getExpiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(15)));
        assertThat(jwt.getId()).isNotBlank();
        assertThat(token.expiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(15)));
        assertThat(token.ttl()).isEqualTo(Duration.ofMinutes(15));
    }

    @Test
    void everyTokenHasItsOwnId() {
        String first = decoderAt(NOW).decode(tokens.issue(admin(AdminRole.VIEWER)).value()).getId();
        String second = decoderAt(NOW).decode(tokens.issue(admin(AdminRole.VIEWER)).value()).getId();

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void tokenIsAcceptedWithinClockSkewAndRejectedAfterIt() {
        String token = tokens.issue(admin(AdminRole.ADMIN)).value();
        Instant expiry = NOW.plus(Duration.ofMinutes(15));

        assertThat(decoderAt(expiry.plusSeconds(29)).decode(token).getSubject()).isEqualTo(ADMIN_ID.toString());
        assertThatThrownBy(() -> decoderAt(expiry.plusSeconds(31)).decode(token))
                .isInstanceOf(JwtException.class)
                .hasMessageContaining("expired");
    }

    @Test
    void tokenIsRejectedBeforeItsNotBeforeTime() {
        String token = tokens.issue(admin(AdminRole.ADMIN)).value();

        assertThatThrownBy(() -> decoderAt(NOW.minusSeconds(60)).decode(token)).isInstanceOf(JwtException.class);
    }

    @Test
    void tamperedSignatureIsRejected() {
        String token = tokens.issue(admin(AdminRole.ADMIN)).value();
        int dot = token.lastIndexOf('.');
        String signingInput = token.substring(0, dot);
        byte[] signature = Base64.getUrlDecoder().decode(token.substring(dot + 1));
        assertThat(signature).hasSize(32); // HMAC-SHA256
        assertThat(decoderAt(NOW).decode(token).getSubject()).isEqualTo(ADMIN_ID.toString());

        // Flip one bit in every byte of the decoded signature in turn (first, middle and last byte included) and
        // re-encode it. Editing the Base64url text instead could change only unused padding bits of the last
        // character, which leaves the signature bytes, and therefore a valid token, unchanged.
        for (int index = 0; index < signature.length; index++) {
            byte[] changed = signature.clone();
            changed[index] ^= 0x01;
            String tampered = signingInput + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(changed);
            assertThat(Base64.getUrlDecoder().decode(tampered.substring(dot + 1))).isNotEqualTo(signature);

            assertThatThrownBy(() -> decoderAt(NOW).decode(tampered)).as("byte %d changed", index)
                    .isInstanceOf(BadJwtException.class);
        }
    }

    @Test
    void tamperedPayloadIsRejected() {
        String[] parts = tokens.issue(admin(AdminRole.VIEWER)).value().split("\\.");
        String payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8)
                .replace("\"VIEWER\"", "\"ADMIN\"");
        String forged = parts[0] + "." + base64Url(payload) + "." + parts[2];

        assertThatThrownBy(() -> decoderAt(NOW).decode(forged)).isInstanceOf(BadJwtException.class);
    }

    @Test
    void unsignedAlgNoneTokenIsRejected() {
        String[] parts = tokens.issue(admin(AdminRole.ADMIN)).value().split("\\.");
        String unsigned = base64Url("{\"alg\":\"none\",\"typ\":\"JWT\"}") + "." + parts[1] + ".";

        assertThatThrownBy(() -> decoderAt(NOW).decode(unsigned)).isInstanceOf(BadJwtException.class);
    }

    @Test
    void tokenSignedWithAnotherSecretIsRejected() {
        AdminSecurityProperties other = properties(TestSecrets.jwtSecret());
        String token = new JwtTokenService(JwtConfiguration.encoder(other.jwt()), other, fixedClock(NOW))
                .issue(admin(AdminRole.ADMIN)).value();

        assertThatThrownBy(() -> decoderAt(NOW).decode(token)).isInstanceOf(BadJwtException.class);
    }

    @Test
    void wrongIssuerIsRejected() {
        String token = signed(claims -> claims.issuer("someone-else"));

        assertThatThrownBy(() -> decoderAt(NOW).decode(token)).isInstanceOf(JwtException.class);
    }

    @Test
    void wrongAudienceIsRejected() {
        String token = signed(claims -> claims.audience(List.of("another-api")));

        assertThatThrownBy(() -> decoderAt(NOW).decode(token)).isInstanceOf(JwtException.class);
    }

    @Test
    void missingRolesClaimIsRejected() {
        String token = signed(claims -> claims.claims(map -> map.remove("roles")));

        assertThatThrownBy(() -> decoderAt(NOW).decode(token)).isInstanceOf(JwtException.class);
    }

    @Test
    void wellFormedTestTokenIsAccepted() {
        // Guards the helper used above: without a modification the hand-built token is valid.
        assertThat(decoderAt(NOW).decode(signed(claims -> { })).getSubject()).isEqualTo(ADMIN_ID.toString());
    }

    @Test
    void issuedTokenToStringHidesTheToken() {
        JwtTokenService.IssuedToken token = tokens.issue(admin(AdminRole.ADMIN));

        assertThat(token.toString()).doesNotContain(token.value());
        assertThat(TokenResponse.bearer(token).toString()).doesNotContain(token.value());
    }

    /** A correctly signed token whose claims are changed by {@code change}. */
    private String signed(Consumer<JwtClaimsSet.Builder> change) {
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder()
                .issuer("apigateway-admin-service")
                .audience(List.of("apigateway-admin"))
                .subject(ADMIN_ID.toString())
                .claim("username", "richa")
                .claim("roles", List.of("ADMIN"))
                .issuedAt(NOW)
                .expiresAt(NOW.plus(Duration.ofMinutes(15)));
        change.accept(claims);
        NimbusJwtEncoder encoder = JwtConfiguration.encoder(properties.jwt());
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).type("JWT").build();
        return encoder.encode(JwtEncoderParameters.from(header, claims.build())).getTokenValue();
    }

    private JwtDecoder decoderAt(Instant instant) {
        return JwtConfiguration.decoder(properties.jwt(), fixedClock(instant));
    }

    private static AdminUser admin(AdminRole role) {
        AdminUser admin = new AdminUser("Richa", "$2a$04$abcdefghijklmnopqrstuuWW4wEjIu4eJr5t1q8MAmzaNh8AGNcQ.", role);
        ReflectionTestUtils.setField(admin, "id", ADMIN_ID);
        return admin;
    }

    private static AdminSecurityProperties properties(String secret) {
        return TestSecurityProperties.defaults().secret(secret).build();
    }

    private static Clock fixedClock(Instant instant) {
        return Clock.fixed(instant, ZoneOffset.UTC);
    }

    private static String base64Url(String text) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }
}
