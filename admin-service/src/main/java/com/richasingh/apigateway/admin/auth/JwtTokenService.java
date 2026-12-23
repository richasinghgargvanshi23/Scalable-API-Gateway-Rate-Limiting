package com.richasingh.apigateway.admin.auth;

import com.richasingh.apigateway.admin.adminuser.AdminUser;
import com.richasingh.apigateway.admin.security.AdminSecurityProperties;
import com.richasingh.apigateway.admin.security.JwtConfiguration;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;

/**
 * Issues signed admin access tokens.
 *
 * <p>Claims: {@code iss}, {@code aud}, {@code sub} (administrator id), {@code username}, {@code roles},
 * {@code iat}, {@code nbf}, {@code exp} and a random {@code jti}. The token is never logged.
 */
@Service
public class JwtTokenService {

    /**
     * @param value     the compact, signed JWT
     * @param expiresAt when it stops being accepted
     * @param ttl       its lifetime
     */
    public record IssuedToken(String value, Instant expiresAt, Duration ttl) {

        /** Never print the token. */
        @Override
        public String toString() {
            return "IssuedToken[value=****, expiresAt=" + expiresAt + ", ttl=" + ttl + "]";
        }
    }

    private final JwtEncoder encoder;
    private final AdminSecurityProperties.Jwt settings;
    private final Clock clock;

    public JwtTokenService(JwtEncoder encoder, AdminSecurityProperties properties, Clock clock) {
        this.encoder = encoder;
        this.settings = properties.jwt();
        this.clock = clock;
    }

    public IssuedToken issue(AdminUser admin) {
        // JWT timestamps have one-second precision.
        Instant issuedAt = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        Instant expiresAt = issuedAt.plus(settings.ttl());

        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(settings.issuer())
                .audience(List.of(settings.audience()))
                .subject(admin.getId().toString())
                .claim(JwtConfiguration.USERNAME_CLAIM, admin.getUsername())
                .claim(JwtConfiguration.ROLES_CLAIM, List.of(admin.getRole().name()))
                .issuedAt(issuedAt)
                .notBefore(issuedAt)
                .expiresAt(expiresAt)
                .id(UUID.randomUUID().toString())
                .build();
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).type("JWT").build();

        String token = encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        return new IssuedToken(token, expiresAt, settings.ttl());
    }
}
