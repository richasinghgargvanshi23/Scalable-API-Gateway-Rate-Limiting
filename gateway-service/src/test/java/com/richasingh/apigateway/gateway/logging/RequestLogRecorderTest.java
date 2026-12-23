package com.richasingh.apigateway.gateway.logging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;

import com.richasingh.apigateway.common.model.RequestOutcome;
import com.richasingh.apigateway.gateway.clientcontext.ClientPrincipal;
import com.richasingh.apigateway.gateway.routing.BackendRouteFactory;
import com.richasingh.apigateway.gateway.web.ClientAddressProperties;
import com.richasingh.apigateway.gateway.web.ClientAddressResolver;
import com.richasingh.apigateway.gateway.web.GatewayOutcome;
import com.richasingh.apigateway.gateway.web.RequestContext;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.HttpMethod;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

class RequestLogRecorderTest {

    private static final Instant STARTED = Instant.parse("2026-12-22T10:00:00Z");

    private final RequestLogBuffer buffer = new RequestLogBuffer(100);
    private final RequestLogProperties properties = new RequestLogProperties(true, "gw-a", 100, 10,
            Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1),
            Duration.ofSeconds(1));
    private final RequestLogRecorder recorder =
            new RequestLogRecorder(buffer, mock(RequestLogWriter.class), properties);

    @Test
    void storesOnlyAllowlistedFieldsAndTheAuthenticatedIdentity() throws Exception {
        UUID serviceId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();
        UUID keyId = UUID.randomUUID();
        UUID requestId = UUID.randomUUID();
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest
                .post("/api/orders/1?token=secret")
                .header("X-API-Key", "agw_secret")
                .header("Authorization", "Bearer jwt")
                .header("X-Client-Id", UUID.randomUUID().toString())
                .remoteAddress(new InetSocketAddress(InetAddress.getByName("203.0.113.9"), 5555)));
        exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR, Route.async().id("orders")
                .uri(URI.create("http://backend.example")).predicate(ignored -> true)
                .metadata(BackendRouteFactory.SERVICE_ID_METADATA, serviceId.toString()).build());
        RequestContext.recordClient(exchange, new ClientPrincipal(clientId, keyId));
        RequestContext.recordRateLimitDegraded(exchange);

        recorder.record(exchange, requestId, STARTED, 201, GatewayOutcome.SUCCESS, 37);

        RequestLogEntry entry = buffer.drain(1).getFirst();
        assertThat(Uuid7.isUuid7(entry.logId())).isTrue();
        assertThat(entry.requestId()).isEqualTo(requestId);
        assertThat(entry.clientId()).isEqualTo(clientId);
        assertThat(entry.apiKeyId()).isEqualTo(keyId);
        assertThat(entry.serviceId()).isEqualTo(serviceId);
        assertThat(entry.routeId()).isEqualTo("orders");
        assertThat(entry.method()).isEqualTo("POST");
        assertThat(entry.path()).isEqualTo("/api/orders/1");
        assertThat(entry.statusCode()).isEqualTo(201);
        assertThat(entry.outcome()).isEqualTo(RequestOutcome.SUCCESS);
        assertThat(entry.latencyMs()).isEqualTo(37);
        assertThat(entry.rateLimitDegraded()).isTrue();
        assertThat(entry.clientIp()).isEqualTo("203.0.113.9");
        assertThat(entry.gatewayInstance()).isEqualTo("gw-a");
        assertThat(entry.createdAt()).isEqualTo(STARTED);
        assertThat(entry.toString()).doesNotContain("secret", "jwt", "Bearer");
    }

    @Test
    void anAnonymousUnroutedRequestHasNoIdentity() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/nowhere"));

        recorder.record(exchange, UUID.randomUUID(), STARTED, 401, GatewayOutcome.AUTH_MISSING, 1);

        RequestLogEntry entry = buffer.drain(1).getFirst();
        assertThat(entry.clientId()).isNull();
        assertThat(entry.apiKeyId()).isNull();
        assertThat(entry.serviceId()).isNull();
        assertThat(entry.routeId()).isNull();
        assertThat(entry.clientIp()).isNull();
        assertThat(entry.outcome()).isEqualTo(RequestOutcome.AUTH_MISSING);
    }

    @Test
    void healthChecksAreNotRecordedButOtherMethodsAndPathsAre() {
        recorder.record(MockServerWebExchange.from(MockServerHttpRequest.get("/actuator/health")),
                UUID.randomUUID(), STARTED, 200, GatewayOutcome.SUCCESS, 1);
        recorder.record(MockServerWebExchange.from(MockServerHttpRequest.get("/actuator/health/liveness")),
                UUID.randomUUID(), STARTED, 200, GatewayOutcome.SUCCESS, 1);
        assertThat(buffer.size()).isZero();

        recorder.record(MockServerWebExchange.from(MockServerHttpRequest.post("/actuator/health")),
                UUID.randomUUID(), STARTED, 404, GatewayOutcome.ROUTE_NOT_FOUND, 1);
        recorder.record(MockServerWebExchange.from(MockServerHttpRequest.get("/actuator/healthz")),
                UUID.randomUUID(), STARTED, 404, GatewayOutcome.ROUTE_NOT_FOUND, 1);
        assertThat(buffer.size()).isEqualTo(2);
    }

    @Test
    void unusualMethodsAndNegativeDurationsAreMadeStorable() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.method(HttpMethod.valueOf("m-search"), URI.create("/a%00b")));

        recorder.record(exchange, UUID.randomUUID(), STARTED, 400, GatewayOutcome.REQUEST_REJECTED, -5);

        RequestLogEntry entry = buffer.drain(1).getFirst();
        assertThat(entry.method()).isEqualTo(RequestLogEntry.OTHER_METHOD);
        // The raw (still percent-encoded) path is stored; control characters cannot occur in it.
        assertThat(entry.path()).isEqualTo("/a%00b");
        assertThat(entry.latencyMs()).isZero();
        assertThat(entry.outcome()).isEqualTo(RequestOutcome.REQUEST_REJECTED);
    }

    @Test
    void ipv6ZoneIdsAreRemovedForTheInetColumn() throws Exception {
        assertThat(RequestLogRecorder.clientIp(new InetSocketAddress(InetAddress.getByName("fe80::1%1"), 1)))
                .doesNotContain("%").startsWith("fe80");
        assertThat(RequestLogRecorder.clientIp(InetSocketAddress.createUnresolved("host", 1))).isNull();
        assertThat(RequestLogRecorder.clientIp(null)).isNull();
    }

    @Test
    void behindAConfiguredTrustedProxyTheClientItReportedIsStored() throws Exception {
        RequestLogRecorder behindProxy = new RequestLogRecorder(buffer, mock(RequestLogWriter.class), properties,
                new ClientAddressResolver(new ClientAddressProperties(List.of("172.30.10.0/24"))));

        behindProxy.record(MockServerWebExchange.from(MockServerHttpRequest.get("/api/x")
                        .header("X-Forwarded-For", "203.0.113.9")
                        .remoteAddress(new InetSocketAddress(InetAddress.getByName("172.30.10.5"), 5555))),
                UUID.randomUUID(), STARTED, 200, GatewayOutcome.SUCCESS, 1);
        // The same header from a caller that is not a trusted proxy is ignored.
        behindProxy.record(MockServerWebExchange.from(MockServerHttpRequest.get("/api/x")
                        .header("X-Forwarded-For", "203.0.113.9")
                        .remoteAddress(new InetSocketAddress(InetAddress.getByName("198.51.100.4"), 5555))),
                UUID.randomUUID(), STARTED, 200, GatewayOutcome.SUCCESS, 1);

        assertThat(buffer.drain(2)).extracting(RequestLogEntry::clientIp)
                .containsExactly("203.0.113.9", "198.51.100.4");
    }

    @Test
    void forwardingHeadersAreIgnoredByDefault() throws Exception {
        recorder.record(MockServerWebExchange.from(MockServerHttpRequest.get("/api/x")
                        .header("X-Forwarded-For", "192.0.2.1")
                        .remoteAddress(new InetSocketAddress(InetAddress.getByName("198.51.100.4"), 5555))),
                UUID.randomUUID(), STARTED, 200, GatewayOutcome.SUCCESS, 1);

        assertThat(buffer.drain(1).getFirst().clientIp()).isEqualTo("198.51.100.4");
    }

    @Test
    void disabledPersistenceRecordsNothing() {
        RequestLogProperties disabled = new RequestLogProperties(false, "gw", 10, 5, Duration.ofSeconds(1),
                Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1));
        new RequestLogRecorder(buffer, mock(RequestLogWriter.class), disabled)
                .record(MockServerWebExchange.from(MockServerHttpRequest.get("/x")), UUID.randomUUID(), STARTED, 200,
                        GatewayOutcome.SUCCESS, 1);

        assertThat(buffer.size()).isZero();
    }

    @Test
    void aRecordThatCannotBeCreatedNeverBreaksTheRequest() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/x"));

        // Status 0 is not storable: the record is refused, counted, and nothing is thrown.
        assertThatCode(() -> recorder.record(exchange, UUID.randomUUID(), STARTED, 0, GatewayOutcome.SUCCESS, 1))
                .doesNotThrowAnyException();
        assertThat(recorder.captureFailures()).isEqualTo(1);
        assertThat(buffer.size()).isZero();
    }

    @Test
    void everyGatewayOutcomeIsAStorableRequestOutcome() {
        assertThat(Arrays.stream(GatewayOutcome.values()).map(Enum::name))
                .containsExactlyInAnyOrderElementsOf(Arrays.stream(RequestOutcome.values()).map(Enum::name).toList());
    }
}
