package com.richasingh.apigateway.admin.security;

import java.time.Clock;
import java.util.Objects;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtAudienceValidator;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.JwtTypeValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;

/**
 * Signing and validation of admin access tokens (HS256 JWTs issued by this service).
 *
 * <p>Spring Boot has no property for an HMAC secret, so the {@link JwtDecoder} is defined here; Boot's own
 * resource-server decoder backs off when this bean exists. The decoder accepts only HS256 (so {@code alg: none}
 * and algorithm-switching tokens are rejected) and checks expiry, not-before, type, issuer, audience and the
 * required claims.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AdminSecurityProperties.class)
public class JwtConfiguration {

    /** Claim holding the administrator's roles, for example {@code ["ADMIN"]}. */
    public static final String ROLES_CLAIM = "roles";

    /** Claim holding the administrator's username; used as the authenticated principal's name. */
    public static final String USERNAME_CLAIM = "username";

    @Bean
    JwtEncoder jwtEncoder(AdminSecurityProperties properties) {
        return encoder(properties.jwt());
    }

    @Bean
    JwtDecoder jwtDecoder(AdminSecurityProperties properties, Clock clock) {
        return decoder(properties.jwt(), clock);
    }

    @Bean
    JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtGrantedAuthoritiesConverter roles = new JwtGrantedAuthoritiesConverter();
        roles.setAuthoritiesClaimName(ROLES_CLAIM);
        roles.setAuthorityPrefix("ROLE_");

        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(roles);
        converter.setPrincipalClaimName(USERNAME_CLAIM);
        return converter;
    }

    /** The HMAC key: the Base64-decoded secret (at least 32 bytes, checked at binding). */
    public static SecretKey signingKey(AdminSecurityProperties.Jwt jwt) {
        return new SecretKeySpec(jwt.secretBytes(), "HmacSHA256");
    }

    public static NimbusJwtEncoder encoder(AdminSecurityProperties.Jwt jwt) {
        return NimbusJwtEncoder.withSecretKey(signingKey(jwt)).algorithm(MacAlgorithm.HS256).build();
    }

    public static NimbusJwtDecoder decoder(AdminSecurityProperties.Jwt jwt, Clock clock) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(signingKey(jwt))
                .macAlgorithm(MacAlgorithm.HS256)
                // The "typ" header is checked by JwtTypeValidator below instead of inside Nimbus.
                .validateType(false)
                .build();

        JwtTimestampValidator timestamps = new JwtTimestampValidator(jwt.clockSkew());
        timestamps.setClock(clock);
        timestamps.setAllowEmptyExpiryClaim(false);

        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                timestamps,
                JwtTypeValidator.jwt(),
                new JwtIssuerValidator(jwt.issuer()),
                new JwtAudienceValidator(jwt.audience()),
                new JwtClaimValidator<>(JwtClaimNames.SUB, Objects::nonNull),
                new JwtClaimValidator<>(USERNAME_CLAIM, Objects::nonNull),
                new JwtClaimValidator<>(ROLES_CLAIM, Objects::nonNull)));
        return decoder;
    }
}
