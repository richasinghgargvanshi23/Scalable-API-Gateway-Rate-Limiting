package com.richasingh.apigateway.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.richasingh.apigateway.e2e.support.ComposeStack;
import com.richasingh.apigateway.e2e.support.Docker;
import com.richasingh.apigateway.e2e.support.Http;
import com.richasingh.apigateway.e2e.support.RequestLogs;
import com.richasingh.apigateway.e2e.support.Scenario;
import com.richasingh.apigateway.e2e.support.Secrets;
import com.richasingh.apigateway.e2e.support.StackTestBase;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;

/** (7) Every proxied request is stored in request_logs by the instance that served it, and analytics report it. */
@Order(6)
class RequestLogAnalyticsE2E extends StackTestBase {

    @Test
    void requestsAreStoredWithOutcomeStatusInstanceAndTheRealClientAddress() {
        Instant from = Instant.now().minus(1, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS);
        Scenario scenario = Scenario.create(admin, client, "logs");
        try {
            String key = scenario.key().value();
            for (int i = 0; i < 4; i++) {
                assertThat(client.status(key, viaNginx(scenario.path("/echo/ok" + i + "?token=query-secret"))))
                        .isEqualTo(200);
            }
            assertThat(client.status(key, viaNginx(scenario.path("/status/500")),
                    "X-Forwarded-For: 203.0.113.99")).isEqualTo(500);
            assertThat(client.status(key, viaNginx(scenario.path("/status/404")))).isEqualTo(404);

            // Scenario.create polled /echo/ready until routed; those rows are left out.
            List<RequestLogs.Row> mine = RequestLogs.awaitRows(stack, scenario.prefix(),
                    row -> !row.path().endsWith("/echo/ready"), 6);

            assertThat(mine).hasSize(6);
            assertThat(mine).extracting(RequestLogs.Row::clientIp).containsOnly(client.ip());
            assertThat(mine).extracting(RequestLogs.Row::gatewayInstance)
                    .allSatisfy(instance -> assertThat(instance).isIn("gateway-1", "gateway-2"));
            // The two instances flush independently, so storage order is not request order.
            assertThat(mine).extracting(row -> row.statusCode() + " " + row.outcome()).containsExactlyInAnyOrder(
                    "200 SUCCESS", "200 SUCCESS", "200 SUCCESS", "200 SUCCESS", "500 UPSTREAM_ERROR",
                    "404 UPSTREAM_CLIENT_ERROR");
            // The path is stored without its query string.
            assertThat(mine).extracting(RequestLogs.Row::path)
                    .noneMatch(path -> path.contains("?") || path.contains("query-secret"));
            assertThat(stack.sql("SELECT count(*) FROM request_logs WHERE path LIKE '%query-secret%'"))
                    .isEqualTo("0");

            // The admin analytics API reports the same requests.
            String query = "?clientId=" + scenario.clientId() + "&from=" + from + "&size=100";
            await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(300)).until(() -> admin
                    .<List<String>>getJson("/api/v1/analytics/requests" + query, "$.content[*].path").stream()
                    .filter(path -> !path.endsWith("/echo/ready")).count() >= 6);
            Http.Response page = admin.get("/api/v1/analytics/requests" + query);
            List<Map<String, Object>> content = page.json("$.content");
            List<Map<String, Object>> measured = content.stream()
                    .filter(row -> !((String) row.get("path")).endsWith("/echo/ready")).toList();
            assertThat(measured).hasSize(6).allSatisfy(row -> {
                assertThat(row.get("clientIp")).isEqualTo(client.ip());
                assertThat(row.get("gatewayInstance")).isIn("gateway-1", "gateway-2");
                assertThat(row.get("serviceId")).isEqualTo(scenario.serviceId());
            });
            Map<String, Object> summary = admin.getJson("/api/v1/analytics/clients/" + scenario.clientId()
                    + "?from=" + from, "$.summary");
            assertThat(((Number) summary.get("totalRequests")).longValue()).isGreaterThanOrEqualTo(6);
            assertThat(((Number) summary.get("failedRequests")).longValue()).isGreaterThanOrEqualTo(2);
        } finally {
            scenario.delete(admin);
        }
    }

    @Test
    void noApiKeyTokenOrPasswordAppearsInAnyServiceLog() {
        // Every key, token and password used so far is known to Secrets; none may be in a container log.
        for (String service : ComposeStack.LONG_RUNNING) {
            String logs = Docker.run(List.of("docker", "logs", ComposeStack.container(service))).output();
            assertThat(Secrets.containsAny(logs)).as("a secret value in the %s log", service).isFalse();
        }
    }
}
