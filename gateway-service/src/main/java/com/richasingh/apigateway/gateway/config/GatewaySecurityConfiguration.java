package com.richasingh.apigateway.gateway.config;

import com.richasingh.apigateway.common.management.ManagementToken;
import com.richasingh.apigateway.gateway.auth.ApiKeyAuthenticationConverter;
import com.richasingh.apigateway.gateway.auth.ApiKeyAuthenticationException;
import com.richasingh.apigateway.gateway.auth.ApiKeyAuthenticationManager;
import com.richasingh.apigateway.gateway.auth.ApiKeyAuthenticationToken;
import com.richasingh.apigateway.gateway.observability.ManagementRequests;
import com.richasingh.apigateway.gateway.web.ClientAddressResolver;
import com.richasingh.apigateway.gateway.web.GatewayError;
import com.richasingh.apigateway.gateway.web.GatewayRejectionException;
import com.richasingh.apigateway.gateway.web.RequestContext;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.web.server.SecurityWebFiltersOrder;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.authentication.AuthenticationWebFilter;
import org.springframework.security.web.server.context.NoOpServerSecurityContextRepository;
import org.springframework.security.web.server.savedrequest.NoOpServerRequestCache;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Spring Security of the gateway. Three stateless filter chains, tried in this order:
 *
 * <ol>
 *   <li><b>Management server</b> (every request received on {@code management.server.port}, Phase 10; see
 *       {@link ManagementRequests}): the liveness and readiness probes are public and show the status only. Everything
 *       else needs the management token ({@code Authorization: Bearer}, compared in constant time by
 *       {@link ManagementToken}): {@code /actuator/prometheus}, the overall and detailed health, {@code info}.
 *       Missing or wrong tokens get {@code 401}; any other path, including API paths, gets {@code 404} and is never
 *       routed.</li>
 *   <li><b>Actuator paths on the API port</b> ({@code /actuator/**}): no actuator endpoint is served there. Every
 *       such path answers like an unknown route (404), with or without an API key, so it neither leaks data nor
 *       reveals that the endpoint exists.</li>
 *   <li><b>API traffic</b> (everything else): every request needs a valid {@code X-API-Key}
 *       ({@link ApiKeyAuthenticationManager}). Authentication runs before routing, so an anonymous caller gets 401
 *       for every path and cannot discover which routes exist. Per-service access is checked after routing by
 *       {@code ServiceAccessGlobalFilter}.</li>
 * </ol>
 *
 * <p>Both chains keep the gateway stateless (no session, saved request, CSRF token, login form, HTTP Basic or
 * generated password) and keep Spring Security's request firewall and default security headers, except
 * {@code Cache-Control}, which is left to the backend. All refusals are rendered by the error boundary as Problem
 * Details.
 */
@Configuration(proxyBeanMethods = false)
public class GatewaySecurityConfiguration {

    /**
     * Paths of the management server anyone on its network may read; they show the status only. The overall
     * {@code /actuator/health} is not among them: it also lists the health group names.
     */
    static final String[] PUBLIC_PROBES = {"/actuator/health/liveness", "/actuator/health/readiness"};

    /** Authority of a request that presented the management token. */
    static final String ACTUATOR_ROLE = "ACTUATOR";

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    SecurityWebFilterChain managementServerSecurityFilterChain(ServerHttpSecurity http, ManagementToken token) {
        return stateless(http)
                .securityMatcher(ManagementRequests.MATCHER)
                .addFilterAt(managementTokenFilter(token), SecurityWebFiltersOrder.AUTHENTICATION)
                .authorizeExchange(exchanges -> exchanges
                        .pathMatchers(HttpMethod.GET, PUBLIC_PROBES).permitAll()
                        .pathMatchers(HttpMethod.GET, "/actuator", "/actuator/**").hasRole(ACTUATOR_ROLE)
                        .anyExchange().denyAll())
                .exceptionHandling(handling -> handling
                        // No token: 401 for actuator paths; anything else on this port does not exist.
                        .authenticationEntryPoint((exchange, denied) -> isActuatorPath(exchange)
                                ? unauthorized(exchange) : status(exchange, HttpStatus.NOT_FOUND))
                        .accessDeniedHandler((exchange, denied) -> status(exchange, HttpStatus.NOT_FOUND)))
                .build();
    }

    /**
     * Authenticates {@code Authorization: Bearer <management token>}. Requests without an {@code Authorization}
     * header continue unauthenticated (public probes only); any other value, including another scheme, is refused
     * with 401. The presented value is never logged.
     */
    static AuthenticationWebFilter managementTokenFilter(ManagementToken token) {
        AuthenticationWebFilter filter = new AuthenticationWebFilter((ReactiveAuthenticationManager) authentication ->
                token.matches(String.valueOf(authentication.getCredentials()))
                        ? Mono.just(UsernamePasswordAuthenticationToken.authenticated("management", null,
                                List.of(new SimpleGrantedAuthority("ROLE_" + ACTUATOR_ROLE))))
                        : Mono.error(new BadCredentialsException("Invalid management token")));
        filter.setServerAuthenticationConverter(exchange -> Mono.justOrEmpty(
                        exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION))
                .map(header -> UsernamePasswordAuthenticationToken.unauthenticated("management",
                        ManagementToken.bearerCredentials(header).orElse(""))));
        filter.setSecurityContextRepository(NoOpServerSecurityContextRepository.getInstance());
        filter.setAuthenticationFailureHandler((webFilterExchange, failure) ->
                unauthorized(webFilterExchange.getExchange()));
        return filter;
    }

    private static boolean isActuatorPath(ServerWebExchange exchange) {
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        return path.equals("/actuator") || path.startsWith("/actuator/");
    }

    private static Mono<Void> unauthorized(ServerWebExchange exchange) {
        exchange.getResponse().getHeaders().set(HttpHeaders.WWW_AUTHENTICATE, "Bearer realm=\"management\"");
        return status(exchange, HttpStatus.UNAUTHORIZED);
    }

    private static Mono<Void> status(ServerWebExchange exchange, HttpStatus status) {
        exchange.getResponse().setStatusCode(status);
        return exchange.getResponse().setComplete();
    }

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE + 1)
    SecurityWebFilterChain managementSecurityFilterChain(ServerHttpSecurity http) {
        return stateless(http)
                .securityMatcher(ServerWebExchangeMatchers.pathMatchers("/actuator", "/actuator/**"))
                .authorizeExchange(exchanges -> exchanges.anyExchange().denyAll())
                .exceptionHandling(handling -> handling
                        // Rendered by the error boundary as 404 ROUTE_NOT_FOUND, like any unknown path.
                        .authenticationEntryPoint((exchange, denied) ->
                                Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND)))
                        .accessDeniedHandler((exchange, denied) ->
                                Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND))))
                .build();
    }

    @Bean
    @Order(Ordered.LOWEST_PRECEDENCE)
    SecurityWebFilterChain apiSecurityFilterChain(ServerHttpSecurity http,
                                                  ApiKeyAuthenticationManager authenticationManager,
                                                  ClientAddressResolver clientAddresses) {
        return stateless(http)
                .addFilterAt(apiKeyAuthenticationFilter(authenticationManager, clientAddresses),
                        SecurityWebFiltersOrder.AUTHENTICATION)
                .authorizeExchange(exchanges -> exchanges.anyExchange().authenticated())
                .exceptionHandling(handling -> handling
                        // No X-API-Key header at all.
                        .authenticationEntryPoint((exchange, denied) ->
                                Mono.error(new GatewayRejectionException(GatewayError.AUTH_MISSING)))
                        .accessDeniedHandler((exchange, denied) ->
                                Mono.error(new GatewayRejectionException(GatewayError.FORBIDDEN_SERVICE))))
                .build();
    }

    static AuthenticationWebFilter apiKeyAuthenticationFilter(ApiKeyAuthenticationManager authenticationManager,
                                                              ClientAddressResolver clientAddresses) {
        AuthenticationWebFilter filter = new AuthenticationWebFilter(authenticationManager);
        filter.setServerAuthenticationConverter(new ApiKeyAuthenticationConverter(clientAddresses));
        filter.setSecurityContextRepository(NoOpServerSecurityContextRepository.getInstance());
        filter.setAuthenticationSuccessHandler((webFilterExchange, authentication) -> {
            if (authentication instanceof ApiKeyAuthenticationToken token && token.clientPrincipal() != null) {
                RequestContext.recordClient(webFilterExchange.getExchange(), token.clientPrincipal());
            }
            return webFilterExchange.getChain().filter(webFilterExchange.getExchange());
        });
        filter.setAuthenticationFailureHandler((webFilterExchange, failure) -> Mono.error(
                failure instanceof ApiKeyAuthenticationException apiKeyFailure
                        ? apiKeyFailure.toRejection()
                        : new GatewayRejectionException(GatewayError.AUTH_UNAVAILABLE, null, failure)));
        return filter;
    }

    private static ServerHttpSecurity stateless(ServerHttpSecurity http) {
        return http
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                .logout(ServerHttpSecurity.LogoutSpec::disable)
                .anonymous(ServerHttpSecurity.AnonymousSpec::disable)
                .requestCache(cache -> cache.requestCache(NoOpServerRequestCache.getInstance()))
                .securityContextRepository(NoOpServerSecurityContextRepository.getInstance())
                .headers(headers -> headers.cache(ServerHttpSecurity.HeaderSpec.CacheSpec::disable));
    }
}
