package com.richasingh.apigateway.gateway.ssrf;

import com.richasingh.apigateway.common.ssrf.HostResolver;
import com.richasingh.apigateway.common.ssrf.UrlSafetyPolicy;
import io.netty.resolver.AddressResolverGroup;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cloud.gateway.config.HttpClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.netty.http.HttpResources;
import reactor.netty.resources.LoopResources;
import reactor.netty.transport.NameResolverProvider;

/**
 * Wires connection-time SSRF protection into the HTTP client that Spring Cloud Gateway uses to call backends.
 *
 * <ul>
 *   <li>Every backend host is resolved through {@link ValidatingAddressResolverGroup}, which delegates to Reactor
 *       Netty's non-blocking DNS resolver and validates each answer against the shared {@link UrlSafetyPolicy}.</li>
 *   <li>Redirects are never followed: a backend's {@code 3xx} response is returned to the caller unchanged, so a
 *       redirect cannot make the gateway itself connect to a destination that was never validated.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(GatewaySsrfProperties.class)
public class GatewaySsrfConfiguration {

    private static final Logger log = LoggerFactory.getLogger(GatewaySsrfConfiguration.class);

    /**
     * The gateway policy never resolves names itself: route loading uses only the syntax check, and connection-time
     * checks receive the addresses the non-blocking resolver already found. A blocking lookup here would be a bug.
     */
    private static final HostResolver NO_BLOCKING_LOOKUPS = host -> {
        throw new UnknownHostException("The gateway never resolves host names through the blocking resolver");
    };

    @Bean
    UrlSafetyPolicy gatewayUrlSafetyPolicy(GatewaySsrfProperties properties) {
        if (properties.allowLoopback()) {
            log.warn("apigw.ssrf.allow-loopback is enabled: the gateway will connect to loopback backends. "
                    + "Use this for local development and tests only, never in a shared or production environment.");
        }
        return new UrlSafetyPolicy(properties.toSettings(), NO_BLOCKING_LOOKUPS);
    }

    /** Reactor Netty's default non-blocking DNS resolver (the one its HTTP client would otherwise use). */
    @Bean(destroyMethod = "close")
    AddressResolverGroup<InetSocketAddress> backendDnsResolverGroup() {
        return NameResolverProvider.builder().build().newNameResolverGroup(HttpResources.get(),
                LoopResources.DEFAULT_NATIVE);
    }

    @Bean(destroyMethod = "")
    ValidatingAddressResolverGroup validatingAddressResolverGroup(
            AddressResolverGroup<InetSocketAddress> backendDnsResolverGroup, UrlSafetyPolicy gatewayUrlSafetyPolicy) {
        // destroyMethod is empty: the delegate bean above is closed by the container on its own.
        return new ValidatingAddressResolverGroup(backendDnsResolverGroup, gatewayUrlSafetyPolicy);
    }

    @Bean
    HttpClientCustomizer ssrfSafeHttpClientCustomizer(ValidatingAddressResolverGroup validatingAddressResolverGroup) {
        return httpClient -> httpClient.followRedirect(false).resolver(validatingAddressResolverGroup);
    }
}
