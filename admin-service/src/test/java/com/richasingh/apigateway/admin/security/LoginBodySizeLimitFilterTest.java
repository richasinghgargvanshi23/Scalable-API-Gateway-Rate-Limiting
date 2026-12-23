package com.richasingh.apigateway.admin.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.richasingh.apigateway.admin.support.TestSecurityProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

class LoginBodySizeLimitFilterTest {

    private static final int LIMIT = 2048;

    private final LoginBodySizeLimitFilter filter =
            new LoginBodySizeLimitFilter(TestSecurityProperties.defaults().build(), JsonMapper.builder().build());

    @Test
    void declaredLengthOverTheLimitIsRejectedWithoutCallingTheChain() throws Exception {
        MockHttpServletRequest request = loginRequest(new byte[LIMIT + 1]);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<Boolean> called = new AtomicReference<>(false);

        filter.doFilter(request, response, (req, res) -> called.set(true));

        assertThat(called.get()).isFalse();
        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(response.getContentType()).startsWith("application/problem+json");
        assertThat(response.getContentAsString()).contains("\"status\":413");
    }

    @Test
    void chunkedBodyOverTheLimitFailsWhileBeingRead() throws Exception {
        MockHttpServletRequest request = chunked(loginRequest(new byte[LIMIT + 100]));

        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            InputStream in = ((HttpServletRequest) req).getInputStream();
            assertThatThrownBy(in::readAllBytes).isInstanceOf(RequestBodyTooLargeException.class);
        });
    }

    @Test
    void chunkedBodyOverTheLimitAlsoFailsThroughTheReaderAndSingleByteReads() throws Exception {
        filter.doFilter(chunked(loginRequest(new byte[LIMIT + 1])), new MockHttpServletResponse(), (req, res) ->
                assertThatThrownBy(() -> {
                    InputStream in = ((HttpServletRequest) req).getInputStream();
                    while (in.read() >= 0) {
                        // read byte by byte
                    }
                }).isInstanceOf(RequestBodyTooLargeException.class));

        filter.doFilter(chunked(loginRequest("a".repeat(LIMIT + 1).getBytes(StandardCharsets.UTF_8))),
                new MockHttpServletResponse(), (req, res) ->
                        assertThatThrownBy(() -> ((HttpServletRequest) req).getReader().lines().count())
                                .hasRootCauseInstanceOf(RequestBodyTooLargeException.class));
    }

    @Test
    void bodyOfExactlyTheLimitPasses() throws Exception {
        byte[] body = new byte[LIMIT];
        FilterChain chain = (req, res) ->
                assertThat(((HttpServletRequest) req).getInputStream().readAllBytes()).hasSize(LIMIT);

        filter.doFilter(chunked(loginRequest(body)), new MockHttpServletResponse(), chain);
        filter.doFilter(loginRequest(body), new MockHttpServletResponse(), chain);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/auth/login", "/api/v1/auth/%6Cogin", "/api/v1/%61uth/login", "/api/v1/auth/%6cogin",
            "/api/v1/auth/%6C%6F%67%69%6E", "/%61%70%69/%76%31/%61%75%74%68/%6C%6F%67%69%6E", "/api/v%31/auth/login"})
    void everyEncodedSpellingOfTheLoginPathIsLimited(String uri) throws Exception {
        MockHttpServletRequest declared = loginRequest(uri, new byte[LIMIT + 1]);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(declared, response, (req, res) -> {
            throw new AssertionError("chain must not be called for " + uri);
        });
        assertThat(response.getStatus()).isEqualTo(413);

        filter.doFilter(chunked(loginRequest(uri, new byte[LIMIT + 1])), new MockHttpServletResponse(), (req, res) ->
                assertThatThrownBy(((HttpServletRequest) req).getInputStream()::readAllBytes)
                        .isInstanceOf(RequestBodyTooLargeException.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/auth/login", "/api/v1/auth/%6Cogin", "/api/v1/%61uth/login",
            "/api/v1/auth/%6C%6F%67%69%6E"})
    void theFilterAndThePublicLoginRuleShareOneMatcher(String uri) {
        assertThat(SecurityConfiguration.LOGIN_REQUEST.matches(new MockHttpServletRequest("POST", uri))).isTrue();
        assertThat(SecurityConfiguration.LOGIN_REQUEST.matches(new MockHttpServletRequest("GET", uri))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/auth/login/", "/api/v1/auth/Login", "/api/v1/auth/%4Cogin", "/api/v1/auth/logins",
            "/api/v1/auth", "/api/v2/auth/login"})
    void lookalikePathsAreNotTheLoginEndpoint(String uri) {
        assertThat(SecurityConfiguration.LOGIN_REQUEST.matches(new MockHttpServletRequest("POST", uri))).isFalse();
    }

    @Test
    void otherRequestsAreNotWrapped() throws Exception {
        MockHttpServletRequest other = new MockHttpServletRequest("POST", "/api/v1/other");
        other.setContent(new byte[LIMIT * 4]);
        MockHttpServletRequest getLogin = new MockHttpServletRequest("GET", "/api/v1/auth/login");
        getLogin.setContent(new byte[LIMIT * 4]);

        for (MockHttpServletRequest request : new MockHttpServletRequest[] {other, getLogin}) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(request, response, (req, res) -> assertThat(req).isSameAs(request));
            assertThat(response.getStatus()).isEqualTo(200);
        }
    }

    private static MockHttpServletRequest loginRequest(byte[] body) {
        return loginRequest("/api/v1/auth/login", body);
    }

    private static MockHttpServletRequest loginRequest(String uri, byte[] body) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", uri);
        request.setContentType("application/json");
        request.setContent(body);
        return request;
    }

    /** The same request, but without a declared length, as with chunked transfer encoding. */
    private static MockHttpServletRequest chunked(MockHttpServletRequest request) {
        return new MockHttpServletRequest(request.getServletContext(), "POST", request.getRequestURI()) {
            {
                setContentType("application/json");
                setContent(request.getContentAsByteArray());
                addHeader("Transfer-Encoding", "chunked");
            }

            @Override
            public int getContentLength() {
                return -1;
            }

            @Override
            public long getContentLengthLong() {
                return -1;
            }
        };
    }
}
