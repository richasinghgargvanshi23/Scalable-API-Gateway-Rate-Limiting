package com.richasingh.apigateway.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.richasingh.apigateway.e2e.support.Http;
import com.richasingh.apigateway.e2e.support.Json;
import com.richasingh.apigateway.e2e.support.RequestLogs;
import com.richasingh.apigateway.e2e.support.Scenario;
import com.richasingh.apigateway.e2e.support.StackTestBase;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;

/**
 * (9) Nginx failover when gateway-1 is stopped and (10) recovery when it returns. Runs last: it stops a gateway.
 */
@Order(9)
class FailoverE2E extends StackTestBase {

    private static Scenario scenario;

    @BeforeAll
    static void createService() {
        scenario = Scenario.create(admin, client, "failover");
    }

    @AfterAll
    static void cleanUp() {
        if (!"healthy".equals(stack.health("gateway-1"))) {
            stack.startAndAwaitHealthy("gateway-1");
        }
        scenario.delete(admin);
    }

    @Test
    @Order(1)
    void withGateway1StoppedEveryRequestIsServedByGateway2() {
        stack.stop("gateway-1");

        for (int i = 0; i < 20; i++) {
            assertThat(Http.withKey(stack.nginxUrl() + scenario.path("/echo/fo" + i), scenario.key().value())
                    .status()).as("request %d", i).isEqualTo(200);
        }
        Http.Response post = Http.send("POST", stack.nginxUrl() + scenario.path("/echo/fo-post"),
                Map.of("X-API-Key", scenario.key().value()), Json.obj("order", 1));
        assertThat(post.status()).isEqualTo(200);
        assertThat(post.<String>json("$.method")).isEqualTo("POST");

        assertThat(RequestLogs.awaitRows(stack, scenario.path("/echo/fo"), 21))
                .extracting(RequestLogs.Row::gatewayInstance).containsOnly("gateway-2");
        assertThat(stack.health("nginx")).isEqualTo("healthy");
        assertThat(stack.health("gateway-2")).isEqualTo("healthy");
    }

    @Test
    @Order(2)
    void whenGateway1ReturnsNginxSendsItTrafficAgain() {
        stack.startAndAwaitHealthy("gateway-1");

        // Nginx retries a failed upstream after its 10 s fail_timeout; wait until gateway-1 serves a request.
        AtomicInteger sent = new AtomicInteger();
        await("gateway-1 serves traffic again").atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(500))
                .until(() -> {
                    int n = sent.getAndIncrement();
                    assertThat(Http.withKey(stack.nginxUrl() + scenario.path("/echo/back" + n),
                            scenario.key().value()).status()).isEqualTo(200);
                    return RequestLogs.withPathPrefix(stack, scenario.path("/echo/back")).stream()
                            .anyMatch(row -> row.gatewayInstance().equals("gateway-1"));
                });

        for (int i = 0; i < 20; i++) {
            assertThat(Http.withKey(stack.nginxUrl() + scenario.path("/echo/after" + i), scenario.key().value())
                    .status()).isEqualTo(200);
        }
        Map<String, Long> byInstance = RequestLogs.awaitRows(stack, scenario.path("/echo/after"), 20).stream()
                .collect(Collectors.groupingBy(RequestLogs.Row::gatewayInstance, Collectors.counting()));
        assertThat(byInstance).containsOnlyKeys("gateway-1", "gateway-2");
        assertThat(byInstance.values()).allSatisfy(count -> assertThat(count).isGreaterThanOrEqualTo(5));
    }
}
