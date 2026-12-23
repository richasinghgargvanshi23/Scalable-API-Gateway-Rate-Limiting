package com.richasingh.apigateway.admin.security;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.session.DisableEncodeUrlFilter;
import org.springframework.security.web.util.matcher.RequestMatcher;
import tools.jackson.databind.json.JsonMapper;

/**
 * HTTP security of admin-service.
 *
 * <ul>
 *   <li>Stateless: no HTTP session; every request carries its own bearer JWT.</li>
 *   <li>CSRF protection is disabled deliberately: browsers never attach bearer tokens automatically, so a
 *       cross-site request cannot carry the administrator's credentials.</li>
 *   <li>Public: {@code POST /api/v1/auth/login}. Spring Security 7.2's resource-server support also serves the
 *       standard, non-sensitive RFC 9728 metadata document at {@code /.well-known/oauth-protected-resource} by
 *       itself. Everything else, including the OpenAPI/Swagger paths (unless {@link ApiDocsProperties#publicAccess()}
 *       is set for local development), needs a valid token.</li>
 *   <li>No actuator endpoint is served on this port (Phase 10): they run only on the management port, whose
 *       requests are handled by {@link ManagementSecurityConfiguration} and never reach this chain.</li>
 *   <li>Management API (Phase 5): {@code GET} needs role {@code ADMIN} or {@code VIEWER}; every other method needs
 *       {@code ADMIN}. The controllers repeat these rules with {@code @PreAuthorize}, so a missing URL rule or a
 *       missing annotation alone can never open a write to a {@code VIEWER}.</li>
 *   <li>{@link LoginBodySizeLimitFilter} is the first filter of the chain, so an oversized login body is
 *       rejected before anything else reads it.</li>
 *   <li>{@link EnableMethodSecurity} lets controllers use {@code @PreAuthorize("hasRole('ADMIN')")}.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
@EnableMethodSecurity
@EnableConfigurationProperties(ApiDocsProperties.class)
public class SecurityConfiguration {

    public static final String LOGIN_PATH = "/api/v1/auth/login";

    /**
     * Every management resource (each pattern also matches the collection path itself). The analytics API is
     * read-only: its GET endpoints are open to ADMIN and VIEWER, and it has no other methods.
     */
    public static final String[] MANAGEMENT_PATHS = {
        "/api/v1/clients/**", "/api/v1/backend-services/**", "/api/v1/rate-limits/**", "/api/v1/analytics/**"};

    private static final String[] API_DOCS_PATHS = {"/v3/api-docs", "/v3/api-docs/**", "/swagger-ui.html",
        "/swagger-ui/**"};

    /**
     * {@code POST /api/v1/auth/login}, matched on the decoded path within the application. The public-access rule
     * and {@link LoginBodySizeLimitFilter} both use this one matcher, so every spelling of the path that reaches the
     * login endpoint (for example {@code /api/v1/auth/%6Cogin}) is also subject to the body-size limit.
     */
    public static final RequestMatcher LOGIN_REQUEST =
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, LOGIN_PATH);

    @Bean
    SecurityFilterChain adminSecurityFilterChain(HttpSecurity http, JwtAuthenticationConverter jwtConverter,
            JsonMapper jsonMapper, AdminSecurityProperties properties, ApiDocsProperties apiDocs) throws Exception {
        ProblemDetailAuthenticationEntryPoint entryPoint = new ProblemDetailAuthenticationEntryPoint(jsonMapper);
        ProblemDetailAccessDeniedHandler accessDeniedHandler = new ProblemDetailAccessDeniedHandler(jsonMapper);

        http
                .addFilterBefore(new LoginBodySizeLimitFilter(properties, jsonMapper), DisableEncodeUrlFilter.class)
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .authorizeHttpRequests(authorize -> {
                    authorize
                            .requestMatchers(LOGIN_REQUEST).permitAll()
                            // Spring Boot's error page, so errors on public endpoints are not turned into 401.
                            .requestMatchers("/error").permitAll()
                            // Management API: reads for both roles, every other method for ADMIN only.
                            .requestMatchers(HttpMethod.GET, MANAGEMENT_PATHS).hasAnyRole("ADMIN", "VIEWER")
                            .requestMatchers(MANAGEMENT_PATHS).hasRole("ADMIN");
                    if (apiDocs.publicAccess()) {
                        authorize.requestMatchers(HttpMethod.GET, API_DOCS_PATHS).permitAll();
                    }
                    authorize.anyRequest().authenticated();
                })
                .oauth2ResourceServer(resourceServer -> resourceServer
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtConverter))
                        .authenticationEntryPoint(entryPoint)
                        .accessDeniedHandler(accessDeniedHandler))
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint(entryPoint)
                        .accessDeniedHandler(accessDeniedHandler));
        return http.build();
    }
}
