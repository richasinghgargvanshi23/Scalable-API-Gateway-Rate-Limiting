package com.richasingh.apigateway.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.admin.support.AdminHttpClient;
import com.richasingh.apigateway.admin.support.PostgresContainerConfiguration;
import com.richasingh.apigateway.admin.support.RedisContainerConfiguration;
import com.richasingh.apigateway.admin.support.SecurityTestConfiguration;
import com.richasingh.apigateway.admin.support.SecurityTestConfiguration.BootstrapCredentials;
import com.richasingh.apigateway.admin.support.TestSecrets;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * The 2 KB login body limit through real embedded Tomcat HTTP requests, for every percent-encoded spelling of the
 * login path that Spring routes to the login endpoint, with both a declared {@code Content-Length} and chunked
 * transfer encoding.
 *
 * <p>"Rejected before the body is parsed" is shown two ways: an oversized body that is <em>not valid JSON</em>
 * still gets 413 (had Jackson parsed it, the answer would be 400), and the per-IP login counter in Redis does not
 * move (the login service, which counts every request, was never called).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresContainerConfiguration.class, RedisContainerConfiguration.class, SecurityTestConfiguration.class})
class LoginBodySizeLimitIT {

    private static final int LIMIT = 2048;

    /** Spellings that Tomcat and Spring decode to {@code /api/v1/auth/login}. */
    static Stream<String> loginPathSpellings() {
        return Stream.of(
                "/api/v1/auth/login",
                "/api/v1/auth/%6Cogin",
                "/api/v1/%61uth/login",
                "/api/v1/auth/%6cogin",
                "/api/v1/auth/%6C%6F%67%69%6E",
                "/%61%70%69/%76%31/%61%75%74%68/%6C%6F%67%69%6E",
                "/api/v%31/auth/login",
                "/%61pi/v1/auth/log%69n");
    }

    static Stream<Arguments> loginPathSpellingsAndTransfer() {
        return loginPathSpellings().flatMap(path -> Stream.of(Arguments.of(path, false), Arguments.of(path, true)));
    }

    @LocalServerPort
    private int port;

    @Autowired private BootstrapCredentials bootstrap;
    @Autowired private StringRedisTemplate redis;
    @Autowired private JsonMapper json;

    private AdminHttpClient client;

    @BeforeEach
    void setUp() {
        client = new AdminHttpClient(port, json);
    }

    @ParameterizedTest(name = "{0} chunked={1}")
    @MethodSource("loginPathSpellingsAndTransfer")
    void oversizedJsonBodyGets413OnEverySpellingOfTheLoginPath(String path, boolean chunked) {
        String username = TestSecrets.username("big");
        byte[] body = ("{\"username\":\"" + username + "\",\"password\":\"" + "p".repeat(LIMIT + 500) + "\"}")
                .getBytes(StandardCharsets.UTF_8);
        long loginRequestsBefore = ipLoginRequests();

        HttpResponse<String> response = client.post(path, body, chunked);

        assertThat(response.statusCode()).isEqualTo(413);
        assertThat(response.headers().firstValue("Content-Type"))
                .hasValueSatisfying(type -> assertThat(type).startsWith("application/problem+json"));
        assertThat(client.body(response).get("status").asInt()).isEqualTo(413);
        // The login service was never called: no IP count, no attempt reservation.
        assertThat(ipLoginRequests()).isEqualTo(loginRequestsBefore);
        assertThat(redis.hasKey(LoginAttemptService.key(username))).isFalse();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("loginPathSpellings")
    void oversizedDeclaredBodyIsRejectedWithoutBeingParsed(String path) {
        byte[] notJson = "x".repeat(LIMIT + 1).getBytes(StandardCharsets.UTF_8);

        HttpResponse<String> response = client.post(path, notJson, false);

        // 400 "not valid JSON" would mean Jackson had read the body; 413 means it was refused first.
        assertThat(response.statusCode()).isEqualTo(413);
    }

    @ParameterizedTest(name = "{0} chunked={1}")
    @MethodSource("loginPathSpellingsAndTransfer")
    void normalLoginStillWorksOnEverySpelling(String path, boolean chunked) {
        HttpResponse<String> response = client.post(path,
                client.loginBody(bootstrap.username(), bootstrap.password()), chunked);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(client.body(response).get("accessToken").asString()).isNotBlank();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(booleans = {false, true})
    void bodyOfExactlyTheLimitIsAccepted(boolean chunked) {
        String prefix = "{\"username\":\"" + bootstrap.username() + "\",\"password\":\"" + bootstrap.password()
                + "\",\"pad\":\"";
        String suffix = "\"}";
        String body = prefix + " ".repeat(LIMIT - prefix.length() - suffix.length()) + suffix;
        assertThat(body.getBytes(StandardCharsets.UTF_8)).hasSize(LIMIT);

        HttpResponse<String> response = client.post("/api/v1/auth/%6Cogin",
                body.getBytes(StandardCharsets.UTF_8), chunked);

        assertThat(response.statusCode()).isEqualTo(200);
    }

    /**
     * Paths that only look like the login path are not the login endpoint: they are refused (Spring Security's
     * firewall, or 401 because they need a token) and never reach the login service, whatever the body size.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "/api/v1/auth/login/",
            "/api/v1/auth/Login",
            "/api/v1/auth/%4Cogin",
            "/api/v1/auth//login",
            "/api/v1/auth/login;x=1",
            "/api/v1/auth%2Flogin",
            "/api/v1/auth/./login",
            "/api/v1/x/../auth/login",
            "/api/v1/auth/login%00"})
    void lookalikePathsNeverReachTheLoginService(String path) {
        long loginRequestsBefore = ipLoginRequests();
        byte[] body = ("{\"username\":\"x\",\"password\":\"" + "p".repeat(10_000) + "\"}")
                .getBytes(StandardCharsets.UTF_8);

        HttpResponse<String> response = client.post(path, body, true);

        assertThat(response.statusCode()).isIn(400, 401, 404);
        assertThat(ipLoginRequests()).isEqualTo(loginRequestsBefore);
    }

    /** Login requests counted for this test client by the per-IP throttle (IPv4 or IPv6 loopback). */
    private long ipLoginRequests() {
        long total = 0;
        for (String address : new String[] {"127.0.0.1", "::1"}) {
            String value = redis.opsForValue().get(LoginRateLimiter.key(address));
            total += value == null ? 0 : Long.parseLong(value);
        }
        return total;
    }
}
