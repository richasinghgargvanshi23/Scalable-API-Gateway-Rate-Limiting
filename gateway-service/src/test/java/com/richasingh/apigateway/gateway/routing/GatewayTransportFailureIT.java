package com.richasingh.apigateway.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

/**
 * Deterministic regression tests for a backend that becomes unavailable: the connection is refused, or an open
 * connection is reset or closed before the response. While the gateway's response is uncommitted every one of these
 * gives the same {@code 503 UPSTREAM_UNAVAILABLE} Problem Details; a failure after the response was committed is not
 * rewritten. Requires Docker for PostgreSQL and Redis.
 */
@ExtendWith(OutputCaptureExtension.class)
class GatewayTransportFailureIT extends GatewayIntegrationTestSupport {

    @Test
    void aRefusedConnectionGivesA503ProblemDetails(CapturedOutput output) {
        givenRoutes(route("tf-refused", "/api/tf-refused", "http://127.0.0.1:" + CLOSED_PORT));

        assertUpstreamUnavailable(get("/api/tf-refused/x"), output, "tf-refused", String.valueOf(CLOSED_PORT));
    }

    @Test
    void aResetBeforeTheResponseGivesTheSame503ProblemDetails(CapturedOutput output) {
        givenRoutes(route("tf-reset", "/api/tf-reset", DROPPING.baseUrl()));
        int before = DROPPING.requests();

        assertUpstreamUnavailable(get("/api/tf-reset/reset-before-response"), output, "tf-reset",
                String.valueOf(DROPPING.port()));
        assertThat(DROPPING.requests()).as("the backend received the request").isGreaterThan(before);
    }

    @Test
    void aResetOfAPooledKeepAliveConnectionGivesTheSame503ProblemDetails(CapturedOutput output) {
        // What a stopped backend looks like when the gateway still holds an idle keep-alive connection to it.
        givenRoutes(route("tf-pooled", "/api/tf-pooled", DROPPING.baseUrl()));
        int connectionsBefore = DROPPING.connections();
        client().get().uri("/api/tf-pooled/ok").exchange().expectStatus().isOk();
        int connectionsAfterFirst = DROPPING.connections();

        assertUpstreamUnavailable(get("/api/tf-pooled/reset-before-response"), output, "tf-pooled",
                String.valueOf(DROPPING.port()));
        assertThat(connectionsAfterFirst).isEqualTo(connectionsBefore + 1);
    }

    @Test
    void aConnectionClosedBeforeTheResponseGivesTheSame503ProblemDetails(CapturedOutput output) {
        givenRoutes(route("tf-closed", "/api/tf-closed", DROPPING.baseUrl()));

        assertUpstreamUnavailable(get("/api/tf-closed/close-before-response"), output, "tf-closed",
                String.valueOf(DROPPING.port()));
    }

    @Test
    void aResetAfterTheResponseWasCommittedIsNotRewritten(CapturedOutput output) throws IOException {
        givenRoutes(route("tf-mid-body", "/api/tf-mid-body", DROPPING.baseUrl()));
        String requestId = UUID.randomUUID().toString();

        String received = rawGet("/api/tf-mid-body/reset-mid-body", requestId);

        // The backend's status line and first bytes reached the client; then the gateway closed the connection
        // instead of appending an error body. The client can tell from the short body (announced length not met).
        assertThat(received).startsWith("HTTP/1.1 200").contains(DroppingBackend.PARTIAL_BODY)
                .doesNotContain("503").doesNotContain("UPSTREAM_UNAVAILABLE").doesNotContain("problem+json");
        assertThat(received.length()).isLessThan(DroppingBackend.ANNOUNCED_LENGTH);
        await().atMost(Duration.ofSeconds(5)).until(() -> output.getOut()
                .contains("Request failed after the response was committed: route=tf-mid-body requestId=" + requestId));
    }

    private EntityExchangeResult<byte[]> get(String path) {
        return client().get().uri(path).exchange()
                .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectBody().jsonPath("$.code").isEqualTo("UPSTREAM_UNAVAILABLE")
                .jsonPath("$.status").isEqualTo(503)
                .returnResult();
    }

    private static void assertUpstreamUnavailable(EntityExchangeResult<byte[]> result, CapturedOutput output,
                                                  String routeId, String backendPort) {
        String body = new String(result.getResponseBody(), StandardCharsets.UTF_8);
        assertThat(body).doesNotContain(backendPort).doesNotContain("127.0.0.1").doesNotContain("Exception")
                .doesNotContainIgnoringCase("reset").doesNotContainIgnoringCase("refused")
                .doesNotContainIgnoringCase("prematurely");
        await().atMost(Duration.ofSeconds(5)).until(() -> output.getOut()
                .contains("route=" + routeId + " status=503 outcome=UPSTREAM_UNAVAILABLE"));
        assertThat(output.getOut()).doesNotContain("Unexpected gateway error: route=" + routeId + " ");
    }

    /**
     * A GET over a plain socket, returning every byte received until the gateway closed (or reset) the connection.
     * An HTTP client library would discard the partial response when the connection fails.
     */
    private String rawGet(String path, String requestId) throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), gatewayPort)) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write(("GET " + path + " HTTP/1.1\r\nHost: 127.0.0.1\r\nX-API-Key: " + ROUTING_KEY.value()
                    + "\r\nX-Request-Id: " + requestId + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            ByteArrayOutputStream received = new ByteArrayOutputStream();
            InputStream in = socket.getInputStream();
            byte[] buffer = new byte[8192];
            try {
                for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
                    received.write(buffer, 0, read);
                }
            } catch (IOException ex) {
                // A reset by the gateway ends the stream as well; what arrived before it is kept.
            }
            return received.toString(StandardCharsets.US_ASCII);
        }
    }
}
