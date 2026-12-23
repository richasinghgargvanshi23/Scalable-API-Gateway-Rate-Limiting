package com.richasingh.apigateway.admin.apikey;

import com.richasingh.apigateway.common.apikey.ApiKeyGenerator;
import com.richasingh.apigateway.common.apikey.ApiKeyHasher;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * API key generation and hashing, shared with the gateway through {@code gateway-common}.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ApiKeyProperties.class)
public class ApiKeyConfiguration {

    @Bean
    ApiKeyHasher apiKeyHasher(ApiKeyProperties properties) {
        return new ApiKeyHasher(properties.pepperBytes());
    }

    @Bean
    ApiKeyGenerator apiKeyGenerator() {
        return new ApiKeyGenerator();
    }
}
