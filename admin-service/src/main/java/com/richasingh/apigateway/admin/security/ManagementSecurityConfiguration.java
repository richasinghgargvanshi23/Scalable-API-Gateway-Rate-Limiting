package com.richasingh.apigateway.admin.security;

import com.richasingh.apigateway.common.management.ManagementToken;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.context.support.WebApplicationContextUtils;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Security of the management server (Phase 10): the actuator runs only on its own port
 * ({@code management.server.port}, default 9081), and this chain handles every request that arrives there. The
 * API port's chain ({@link SecurityConfiguration}) never sees them, and the management server serves no API.
 *
 * <ul>
 *   <li>Public: {@code GET /actuator/health/liveness} and {@code /actuator/health/readiness}; they show the status
 *       only.</li>
 *   <li>Everything else under {@code /actuator} ({@code prometheus}, the overall and detailed health, {@code info})
 *       needs the management token as {@code Authorization: Bearer} ({@code ADMIN_MANAGEMENT_TOKEN}), compared in
 *       constant time by {@link ManagementToken}. Admin JWTs are not accepted here. Without it: 401 with an empty
 *       body. A wrong token is always 401, even on the public probes.</li>
 *   <li>Any other path or method: 404.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class ManagementSecurityConfiguration {

    /** Server namespace of Spring Boot's management child context (separate management port). */
    static final String MANAGEMENT_NAMESPACE = "management";

    /** Paths of the management server anyone on its network may read; they show the status only. */
    static final String[] PUBLIC_PROBES = {"/actuator/health/liveness", "/actuator/health/readiness"};

    static final String AUTHORITY = "ROLE_ACTUATOR";

    /** True for requests that arrived on the management server. */
    static final RequestMatcher MANAGEMENT_REQUEST = request -> {
        WebApplicationContext context = WebApplicationContextUtils.getWebApplicationContext(request.getServletContext());
        return WebServerApplicationContext.hasServerNamespace(context, MANAGEMENT_NAMESPACE);
    };

    private static final RequestMatcher ACTUATOR_PATHS = request -> {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return path.equals("/actuator") || path.startsWith("/actuator/");
    };

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    SecurityFilterChain managementServerSecurityFilterChain(HttpSecurity http, ManagementToken token)
            throws Exception {
        PathPatternRequestMatcher.Builder paths = PathPatternRequestMatcher.withDefaults();
        http
                .securityMatcher(MANAGEMENT_REQUEST)
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .addFilterBefore(new ManagementTokenFilter(token), AnonymousAuthenticationFilter.class)
                .authorizeHttpRequests(authorize -> {
                    for (String probe : PUBLIC_PROBES) {
                        authorize.requestMatchers(paths.matcher(HttpMethod.GET, probe)).permitAll();
                    }
                    authorize
                            .requestMatchers(paths.matcher(HttpMethod.GET, "/actuator"),
                                    paths.matcher(HttpMethod.GET, "/actuator/**")).hasAuthority(AUTHORITY)
                            .anyRequest().denyAll();
                })
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint((request, response, ex) -> {
                            if (ACTUATOR_PATHS.matches(request) && HttpMethod.GET.matches(request.getMethod())) {
                                unauthorized(response);
                            } else {
                                notFound(response);
                            }
                        })
                        .accessDeniedHandler((request, response, ex) -> notFound(response)));
        return http.build();
    }

    /** An empty 404, written directly (no error dispatch, which would pass through this chain again). */
    private static void notFound(HttpServletResponse response) {
        response.setStatus(HttpServletResponse.SC_NOT_FOUND);
        response.setContentLength(0);
    }

    private static void unauthorized(HttpServletResponse response) {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer realm=\"management\"");
        response.setContentLength(0);
    }

    /**
     * Authenticates a request carrying the management token. A request with any other {@code Authorization} header
     * (a wrong token, another scheme, an admin JWT) is refused with 401 at once; one without the header goes on as
     * anonymous. The token is never logged.
     */
    static final class ManagementTokenFilter extends OncePerRequestFilter {

        private final ManagementToken token;
        private final SecurityContextHolderStrategy contexts = SecurityContextHolder.getContextHolderStrategy();

        ManagementTokenFilter(ManagementToken token) {
            this.token = token;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            String header = request.getHeader(HttpHeaders.AUTHORIZATION);
            if (header == null) {
                chain.doFilter(request, response);
                return;
            }
            Optional<String> credentials = ManagementToken.bearerCredentials(header);
            if (credentials.isEmpty() || !token.matches(credentials.get())) {
                unauthorized(response);
                return;
            }
            SecurityContext context = contexts.createEmptyContext();
            context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated("management", null,
                    List.of(new SimpleGrantedAuthority(AUTHORITY))));
            contexts.setContext(context);
            try {
                chain.doFilter(request, response);
            } finally {
                contexts.clearContext();
            }
        }
    }
}
