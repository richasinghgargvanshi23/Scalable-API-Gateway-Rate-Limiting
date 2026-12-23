package com.richasingh.apigateway.gateway.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.ConnectException;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.PrematureCloseException;

/**
 * The error boundary's two paths for a transport failure of the backend connection: before the response is
 * committed it becomes the 503 Problem Details response, whichever way the connection failed; after the response is
 * committed nothing is rewritten and the failure propagates, so the server closes the client connection.
 */
class ErrorBoundaryWebFilterTest {

    private final ErrorBoundaryWebFilter boundary =
            new ErrorBoundaryWebFilter(new ErrorClassifier(), new ProblemResponseWriter());

    private static List<Throwable> transportFailures() {
        return List.of(new ConnectException("Connection refused: /127.0.0.1:1"),
                new SocketException("Connection reset"),
                PrematureCloseException.TEST_EXCEPTION);
    }

    @Test
    void aRefusedOrLostConnectionBeforeTheResponseGivesTheSame503ProblemDetails() {
        for (Throwable failure : transportFailures()) {
            MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/orders/1"));

            boundary.filter(exchange, ignored -> Mono.error(failure)).block();

            assertThat(exchange.getResponse().getStatusCode()).as(failure.toString())
                    .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(exchange.getResponse().getHeaders().getContentType())
                    .isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
            String body = exchange.getResponse().getBodyAsString().block();
            assertThat(body).contains("\"code\":\"UPSTREAM_UNAVAILABLE\"")
                    .doesNotContain("127.0.0.1").doesNotContain("Exception").doesNotContainIgnoringCase("reset")
                    .doesNotContainIgnoringCase("refused").doesNotContainIgnoringCase("prematurely");
            assertThat(RequestContext.recordedOutcome(exchange)).contains(GatewayOutcome.UPSTREAM_UNAVAILABLE);
        }
    }

    @Test
    void aFailureAfterTheResponseWasCommittedIsPropagatedAndNothingIsRewritten() {
        for (Throwable failure : transportFailures()) {
            MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/orders/1"));

            // The backend's status and first body bytes were already sent to the client, then its connection failed.
            Mono<Void> backendFailsMidStream = Mono.defer(() -> {
                exchange.getResponse().setStatusCode(HttpStatus.OK);
                return exchange.getResponse().writeWith(Flux.just(DefaultDataBufferFactory.sharedInstance
                        .wrap("partial".getBytes(StandardCharsets.UTF_8))));
            }).then(Mono.error(failure));

            assertThatThrownBy(() -> boundary.filter(exchange, ignored -> backendFailsMidStream).block())
                    .satisfies(thrown -> assertThat(thrown == failure || thrown.getCause() == failure)
                            .as("the original failure propagates: %s", thrown).isTrue());
            assertThat(exchange.getResponse().isCommitted()).isTrue();
            assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(exchange.getResponse().getBodyAsString().block()).isEqualTo("partial");
            assertThat(RequestContext.recordedOutcome(exchange)).isEmpty();
        }
    }
}
