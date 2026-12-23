package com.richasingh.apigateway.gateway.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.SignalType;

/** Request ids, outcomes, log sanitising and the Problem Details body. */
class RequestContextTest {

    @Test
    void aWellFormedClientRequestIdIsKept() {
        UUID id = UUID.randomUUID();

        assertThat(RequestContext.requestIdFrom(id.toString())).isEqualTo(id);
        assertThat(RequestContext.requestIdFrom(id.toString().toUpperCase())).isEqualTo(id);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"not-a-uuid", "123", "00000000-0000-0000-0000-00000000000g",
            "3f0c1e9e-1c1b-4c55-9a43-6e3e2d2c1a0b\r\nX-Injected: 1", "1-1-1-1-1"})
    void anythingElseIsReplacedByANewId(String header) {
        UUID id = RequestContext.requestIdFrom(header);

        assertThat(id).isNotNull();
        assertThat(id.toString()).isNotEqualTo(header);
    }

    @Test
    void outcomesFollowTheStatusAndWhetherTheRequestWasRouted() {
        assertThat(RequestContextWebFilter.outcomeOf(200, true, SignalType.ON_COMPLETE))
                .isEqualTo(GatewayOutcome.SUCCESS);
        assertThat(RequestContextWebFilter.outcomeOf(302, true, SignalType.ON_COMPLETE))
                .isEqualTo(GatewayOutcome.SUCCESS);
        assertThat(RequestContextWebFilter.outcomeOf(404, true, SignalType.ON_COMPLETE))
                .isEqualTo(GatewayOutcome.UPSTREAM_CLIENT_ERROR);
        assertThat(RequestContextWebFilter.outcomeOf(500, true, SignalType.ON_COMPLETE))
                .isEqualTo(GatewayOutcome.UPSTREAM_ERROR);
        assertThat(RequestContextWebFilter.outcomeOf(404, false, SignalType.ON_COMPLETE))
                .isEqualTo(GatewayOutcome.ROUTE_NOT_FOUND);
        assertThat(RequestContextWebFilter.outcomeOf(400, false, SignalType.ON_COMPLETE))
                .isEqualTo(GatewayOutcome.REQUEST_REJECTED);
        assertThat(RequestContextWebFilter.outcomeOf(200, false, SignalType.ON_COMPLETE))
                .isEqualTo(GatewayOutcome.SUCCESS);
        assertThat(RequestContextWebFilter.outcomeOf(200, true, SignalType.ON_ERROR))
                .isEqualTo(GatewayOutcome.GATEWAY_ERROR);
    }

    @Test
    void loggedPathsCannotBreakTheLogLine() {
        assertThat(RequestContextWebFilter.sanitise("/a\r\nfake=\"line\"\t"))
                .isEqualTo("/a__fake=_line__");
    }

    @Test
    void problemBodyHasOnlyFixedFieldsAndTheRequestId() {
        String json = ProblemResponseWriter.json(GatewayError.UPSTREAM_UNAVAILABLE,
                "3f0c1e9e-1c1b-4c55-9a43-6e3e2d2c1a0b");

        assertThat(json).isEqualTo("{\"type\":\"about:blank\",\"title\":\"Service Unavailable\",\"status\":503,"
                + "\"detail\":\"The upstream service is currently unavailable.\",\"code\":\"UPSTREAM_UNAVAILABLE\","
                + "\"requestId\":\"3f0c1e9e-1c1b-4c55-9a43-6e3e2d2c1a0b\"}");
    }

    @Test
    void everyGatewayErrorHasTheDocumentedStatus() {
        assertThat(GatewayError.ROUTE_NOT_FOUND.status()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(GatewayError.UPSTREAM_TIMEOUT.status()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
        assertThat(GatewayError.UPSTREAM_UNAVAILABLE.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(GatewayError.SSRF_BLOCKED.status()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(GatewayError.GATEWAY_ERROR.status()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(GatewayError.AUTH_MISSING.status()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(GatewayError.AUTH_INVALID.status()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(GatewayError.CLIENT_SUSPENDED.status()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(GatewayError.FORBIDDEN_SERVICE.status()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(GatewayError.AUTH_THROTTLED.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(GatewayError.AUTH_UNAVAILABLE.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test
    void missingAndInvalidKeysGetIdenticalResponses() {
        String requestId = "3f0c1e9e-1c1b-4c55-9a43-6e3e2d2c1a0b";
        assertThat(ProblemResponseWriter.json(GatewayError.AUTH_MISSING, requestId))
                .isEqualTo(ProblemResponseWriter.json(GatewayError.AUTH_INVALID, requestId));
        assertThat(GatewayError.AUTH_MISSING.outcome()).isNotEqualTo(GatewayError.AUTH_INVALID.outcome());
    }

    @Test
    void unauthorizedResponsesCarryAChallengeAndThrottledOnesARetryAfter() {
        MockServerWebExchange unauthorized = MockServerWebExchange.from(MockServerHttpRequest.get("/api/x"));
        new ProblemResponseWriter().write(unauthorized, GatewayError.AUTH_INVALID).block();
        assertThat(unauthorized.getResponse().getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE))
                .isEqualTo("ApiKey realm=\"api-gateway\", header=\"X-API-Key\"");
        assertThat(unauthorized.getResponse().getHeaders().containsHeader(HttpHeaders.RETRY_AFTER)).isFalse();

        MockServerWebExchange throttled = MockServerWebExchange.from(MockServerHttpRequest.get("/api/x"));
        new ProblemResponseWriter().write(throttled, GatewayError.AUTH_THROTTLED, Duration.ofMillis(41_200)).block();
        assertThat(throttled.getResponse().getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(throttled.getResponse().getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("42");
        assertThat(throttled.getResponse().getHeaders().containsHeader(HttpHeaders.WWW_AUTHENTICATE)).isFalse();
        assertThat(ProblemResponseWriter.retryAfterSeconds(Duration.ZERO)).isEqualTo(1);
    }
}
