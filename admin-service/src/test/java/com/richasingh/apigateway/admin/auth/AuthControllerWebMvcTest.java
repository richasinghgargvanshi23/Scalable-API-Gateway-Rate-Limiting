package com.richasingh.apigateway.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.richasingh.apigateway.admin.adminuser.AdminRole;
import com.richasingh.apigateway.admin.adminuser.AdminUser;
import com.richasingh.apigateway.admin.observability.LoginMetrics;
import com.richasingh.apigateway.admin.security.AdminSecurityProperties;
import com.richasingh.apigateway.admin.security.JwtConfiguration;
import com.richasingh.apigateway.admin.security.SecurityConfiguration;
import com.richasingh.apigateway.admin.shared.time.ClockConfiguration;
import com.richasingh.apigateway.admin.support.TestSecrets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/**
 * Web layer with the real security configuration and real JWT validation; the login service is mocked.
 */
@WebMvcTest(controllers = AuthController.class)
@Import({SecurityConfiguration.class, JwtConfiguration.class, ClockConfiguration.class, LoginMetrics.class,
        AuthControllerWebMvcTest.RoleCheckController.class})
class AuthControllerWebMvcTest {

    private static final String JWT_SECRET = TestSecrets.jwtSecret();
    /** MockMvc's default remote address. */
    private static final String REMOTE = "127.0.0.1";

    @DynamicPropertySource
    static void securityProperties(DynamicPropertyRegistry registry) {
        registry.add("admin.security.jwt.secret", () -> JWT_SECRET);
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JsonMapper json;

    @Autowired
    private JwtEncoder encoder;

    @Autowired
    private AdminSecurityProperties properties;

    @MockitoBean
    private AdminLoginService loginService;

    @Autowired
    private LoginMetrics loginMetrics;

    @Test
    void loginReturnsABearerTokenThatMustNotBeCached() throws Exception {
        when(loginService.login("richa", "correct-password", REMOTE)).thenReturn(
                new JwtTokenService.IssuedToken("signed-token", Instant.now().plusSeconds(900), Duration.ofMinutes(15)));

        mvc.perform(login("richa", "correct-password"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.accessToken").value("signed-token"))
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.expiresIn").value(900));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"73 x a", "25 x euro (75 bytes)", "19 x emoji (76 bytes)"})
    void passwordOver72Utf8BytesIsRejectedBeforeTheLoginService(String caseName) throws Exception {
        String password = switch (caseName) {
            case "73 x a" -> "a".repeat(73);
            case "25 x euro (75 bytes)" -> "\u20AC".repeat(25);
            default -> "\uD83D\uDE00".repeat(19);
        };

        MvcResult result = mvc.perform(login("richa", password))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.errors[0].field").value("password"))
                .andExpect(jsonPath("$.errors[0].message").value("must be at most 72 bytes in UTF-8"))
                .andReturn();

        assertThat(result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8))
                .doesNotContain(password);
        verifyNoInteractions(loginService);
    }

    @Test
    void passwordOfExactly72Utf8BytesReachesTheLoginService() throws Exception {
        String password = "\u20AC".repeat(24);
        when(loginService.login("richa", password, REMOTE)).thenThrow(new BadCredentialsException("x"));

        mvc.perform(login("richa", password)).andExpect(status().isUnauthorized());
        verify(loginService).login("richa", password, REMOTE);
    }

    @Test
    void blankFieldsAreRejected() throws Exception {
        mvc.perform(login(" ", ""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Request validation failed"))
                .andExpect(jsonPath("$.errors.length()").value(2));
        verifyNoInteractions(loginService);
    }

    @Test
    void malformedJsonIsRejected() throws Exception {
        mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON).content("{not json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("The request body is not valid JSON"));
    }

    @Test
    void badCredentialsGiveAGeneric401() throws Exception {
        when(loginService.login("richa", "wrong-password", REMOTE)).thenThrow(new BadCredentialsException("x"));

        mvc.perform(login("richa", "wrong-password"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.detail").value("Invalid username or password"));
    }

    @Test
    void lockedUsernameGives429WithRetryAfterInSeconds() throws Exception {
        when(loginService.login("richa", "any-password", REMOTE))
                .thenThrow(new AccountLockedException(Duration.ofMillis(61_500)));

        mvc.perform(login("richa", "any-password"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "62"))
                .andExpect(jsonPath("$.status").value(429));
    }

    @Test
    void redisUnavailableGives503() throws Exception {
        when(loginService.login("richa", "any-password", REMOTE))
                .thenThrow(new LoginUnavailableException(new QueryTimeoutException("timeout")));

        mvc.perform(login("richa", "any-password"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.detail").value("Login is temporarily unavailable. Try again later."));
    }

    @Test
    void ipThrottleGives429WithRetryAfter() throws Exception {
        when(loginService.login("richa", "any-password", REMOTE))
                .thenThrow(new LoginRateLimitedException(Duration.ofMillis(30_200)));

        mvc.perform(login("richa", "any-password"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "31"))
                .andExpect(jsonPath("$.detail").value("Too many login requests. Try again later."));
    }

    @Test
    void noPasswordCheckCapacityGives503WithRetryAfter() throws Exception {
        when(loginService.login("richa", "any-password", REMOTE))
                .thenThrow(new LoginCapacityExceededException(Duration.ofSeconds(1)));

        mvc.perform(login("richa", "any-password"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(jsonPath("$.detail").value("Login is busy. Try again shortly."));
    }

    @Test
    void everyLoginOutcomeIsCountedByResult() throws Exception {
        Map<LoginMetrics.Result, RuntimeException> failures = Map.of(
                LoginMetrics.Result.INVALID_CREDENTIALS, new BadCredentialsException("x"),
                LoginMetrics.Result.LOCKED, new AccountLockedException(Duration.ofSeconds(60)),
                LoginMetrics.Result.THROTTLED, new LoginRateLimitedException(Duration.ofSeconds(30)),
                LoginMetrics.Result.CAPACITY, new LoginCapacityExceededException(Duration.ofSeconds(1)),
                LoginMetrics.Result.UNAVAILABLE, new LoginUnavailableException(new QueryTimeoutException("t")));
        for (Map.Entry<LoginMetrics.Result, RuntimeException> failure : failures.entrySet()) {
            long before = loginMetrics.count(failure.getKey());
            doThrow(failure.getValue()).when(loginService).login("counted", "any-password", REMOTE);

            mvc.perform(login("counted", "any-password"));

            assertThat(loginMetrics.count(failure.getKey())).as(failure.getKey().label()).isEqualTo(before + 1);
        }

        long successes = loginMetrics.count(LoginMetrics.Result.SUCCESS);
        doReturn(new JwtTokenService.IssuedToken("signed-token", Instant.now().plusSeconds(900),
                Duration.ofMinutes(15))).when(loginService).login("counted", "correct-password", REMOTE);
        mvc.perform(login("counted", "correct-password")).andExpect(status().isOk());
        assertThat(loginMetrics.count(LoginMetrics.Result.SUCCESS)).isEqualTo(successes + 1);

        // A request rejected by validation never reaches the login service and is not an attempt.
        long total = java.util.Arrays.stream(LoginMetrics.Result.values()).mapToLong(loginMetrics::count).sum();
        mvc.perform(login("counted", "")).andExpect(status().isBadRequest());
        assertThat(java.util.Arrays.stream(LoginMetrics.Result.values()).mapToLong(loginMetrics::count).sum())
                .isEqualTo(total);
    }

    @Test
    void clientAddressIsTheTcpPeerAndForwardedHeadersAreIgnored() throws Exception {
        when(loginService.login("richa", "any-password", "203.0.113.7")).thenThrow(new BadCredentialsException("x"));

        mvc.perform(login("richa", "any-password")
                        .with(request -> {
                            request.setRemoteAddr("203.0.113.7");
                            return request;
                        })
                        .header("X-Forwarded-For", "198.51.100.1")
                        .header("X-Real-IP", "198.51.100.2")
                        .header("Forwarded", "for=198.51.100.3"))
                .andExpect(status().isUnauthorized());
        verify(loginService).login("richa", "any-password", "203.0.113.7");
    }

    @Test
    void declaredBodyOverTheLimitGives413BeforeParsing() throws Exception {
        String big = "{\"username\":\"richa\",\"password\":\"" + "x".repeat(3000) + "\"}";

        mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON).content(big))
                .andExpect(status().isContentTooLarge())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(413));
        verifyNoInteractions(loginService);
    }

    @Test
    void largeBodiesAreOnlyLimitedOnTheLoginEndpoint() throws Exception {
        mvc.perform(post("/api/v1/other").contentType(MediaType.APPLICATION_JSON).content("x".repeat(5000)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void meWithoutATokenIs401WithBearerChallenge() throws Exception {
        mvc.perform(get("/api/v1/auth/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate",
                        "Bearer resource_metadata=\"http://localhost/.well-known/oauth-protected-resource\""))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(401));
    }

    @Test
    void meWithAValidTokenReturnsTheIdentityInIt() throws Exception {
        mvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token(AdminRole.VIEWER, Clock.systemUTC())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("richa"))
                .andExpect(jsonPath("$.roles[0]").value("VIEWER"))
                .andExpect(jsonPath("$.id").isNotEmpty());
    }

    @Test
    void expiredTokenIs401WithInvalidTokenError() throws Exception {
        Clock anHourAgo = Clock.fixed(Instant.now().minus(Duration.ofHours(1)), ZoneOffset.UTC);

        mvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token(AdminRole.ADMIN, anHourAgo)))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", org.hamcrest.Matchers.containsString("invalid_token")));
    }

    @Test
    void garbageTokenIs401() throws Exception {
        mvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer not-a-jwt"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void viewerIsForbiddenFromAnAdminOnlyOperation() throws Exception {
        mvc.perform(get("/test/admin-only").header("Authorization", "Bearer " + token(AdminRole.VIEWER, Clock.systemUTC())))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(403));
    }

    @Test
    void adminMayUseAnAdminOnlyOperation() throws Exception {
        mvc.perform(get("/test/admin-only").header("Authorization", "Bearer " + token(AdminRole.ADMIN, Clock.systemUTC())))
                .andExpect(status().isOk());
    }

    @Test
    void viewerMayUseAReadOperation() throws Exception {
        mvc.perform(get("/test/read").header("Authorization", "Bearer " + token(AdminRole.VIEWER, Clock.systemUTC())))
                .andExpect(status().isOk());
    }

    @Test
    void everyOtherPathNeedsAToken() throws Exception {
        mvc.perform(get("/api/v1/anything")).andExpect(status().isUnauthorized());
        mvc.perform(get("/v3/api-docs")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/auth/login")).andExpect(status().isUnauthorized());
        // No actuator path is public on the API port (actuator runs only on the management port since Phase 10).
        mvc.perform(get("/actuator/health")).andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/health/db")).andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/health/redis")).andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/health/liveness")).andExpect(status().isUnauthorized());
    }

    @Test
    void springSecurityServesOnlyStandardResourceMetadataPublicly() throws Exception {
        MvcResult result = mvc.perform(get("/.well-known/oauth-protected-resource"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resource").value("http://localhost"))
                .andReturn();

        assertThat(result.getResponse().getContentAsString()).doesNotContain(JWT_SECRET);
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder login(String username, String password) {
        return post("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("username", username, "password", password)));
    }

    private String token(AdminRole role, Clock clock) {
        AdminUser admin = new AdminUser("richa", "$2a$04$hash", role);
        ReflectionTestUtils.setField(admin, "id", UUID.randomUUID());
        return new JwtTokenService(encoder, properties, clock).issue(admin).value();
    }

    /** Test-only endpoints that exercise method security (@PreAuthorize) the way Phase 5 endpoints will. */
    @RestController
    static class RoleCheckController {

        @GetMapping("/test/admin-only")
        @PreAuthorize("hasRole('ADMIN')")
        String adminOnly() {
            return "ok";
        }

        @GetMapping("/test/read")
        @PreAuthorize("hasAnyRole('ADMIN', 'VIEWER')")
        String read() {
            return "ok";
        }
    }
}
