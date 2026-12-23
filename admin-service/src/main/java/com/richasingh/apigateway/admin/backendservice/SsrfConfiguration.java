package com.richasingh.apigateway.admin.backendservice;

import com.richasingh.apigateway.common.ssrf.HostResolver;
import com.richasingh.apigateway.common.ssrf.UrlSafetyPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The SSRF policy applied when a backend service is created or updated. Host names are resolved with the operating
 * system's resolver. The {@link HostResolver} bean can be replaced, for example to simulate DNS answers; the unit
 * tests of the policy use such a fake resolver, and the integration tests use IP literals, which need no DNS.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(SsrfProperties.class)
public class SsrfConfiguration {

    private static final Logger log = LoggerFactory.getLogger(SsrfConfiguration.class);

    @Bean
    HostResolver hostResolver() {
        return HostResolver.SYSTEM;
    }

    @Bean
    UrlSafetyPolicy urlSafetyPolicy(SsrfProperties properties, HostResolver hostResolver) {
        if (properties.allowLoopback()) {
            log.warn("apigw.ssrf.allow-loopback is enabled: loopback backend targets are accepted. "
                    + "Use this for local development only, never in a shared or production environment.");
        }
        return new UrlSafetyPolicy(properties.toSettings(), hostResolver);
    }
}
