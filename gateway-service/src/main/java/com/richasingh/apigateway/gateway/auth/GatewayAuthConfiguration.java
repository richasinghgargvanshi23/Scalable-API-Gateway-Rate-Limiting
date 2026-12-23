package com.richasingh.apigateway.gateway.auth;

import com.richasingh.apigateway.common.apikey.ApiKeyHasher;
import java.time.Clock;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** API-key authentication beans (Phase 7). */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(GatewayAuthProperties.class)
public class GatewayAuthConfiguration {

    /** The same hashing code as admin-service, with the shared pepper; the pepper is never logged. */
    @Bean
    ApiKeyHasher apiKeyHasher(GatewayAuthProperties properties) {
        return new ApiKeyHasher(properties.pepperBytes());
    }

    @Bean
    Clock gatewayClock() {
        return Clock.systemUTC();
    }

    @Bean
    ApiKeyAuthenticationManager apiKeyAuthenticationManager(ApiKeyHasher hasher, CredentialCache credentials,
                                                            AuthFailureThrottle throttle, Clock clock) {
        return new ApiKeyAuthenticationManager(hasher, credentials, throttle, clock);
    }
}
