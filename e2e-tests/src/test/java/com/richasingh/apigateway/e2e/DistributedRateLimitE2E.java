package com.richasingh.apigateway.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.richasingh.apigateway.e2e.support.AdminApi;
import com.richasingh.apigateway.e2e.support.Http;
import com.richasingh.apigateway.e2e.support.RequestLogs;
import com.richasingh.apigateway.e2e.support.Scenario;
import com.richasingh.apigateway.e2e.support.StackTestBase;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;

/** (5) One Redis token bucket per client and service, shared by both gateway instances behind Nginx. */
@Order(4)
class DistributedRateLimitE2E extends StackTestBase {

    private static final int CAPACITY = 5;

    @Test
    void aClientGetsExactlyItsBurstAcrossBothGatewaysThen429() {
        Scenario scenario = Scenario.create(admin, client, "limit");
        try {
            // No refill during the test: 1 token per hour.
            admin.createPolicy(scenario.serviceId(), CAPACITY, 1, 3600);
            // A second client of the same service waits until both gateways use the policy; it has its own bucket
            // (one per client and service), so the measured client's tokens are untouched.
            String watcher = admin.createClient("e2e watcher " + scenario.suffix());
            AdminApi.ApiKey watcherKey = admin.createKey(watcher);
            admin.grant(watcher, scenario.serviceId());
            for (int instance = 1; instance <= 2; instance++) {
                String url = viaGateway(instance, scenario.path("/echo/watch"));
                await("gateway-" + instance + " applies the policy").atMost(Duration.ofSeconds(60))
                        .pollInterval(Duration.ofMillis(250))
                        .until(() -> client.get(watcherKey.value(), url).toLowerCase()
                                .contains("x-ratelimit-limit: " + CAPACITY));
            }

            List<Integer> statuses = new ArrayList<>();
            Http.Response last = null;
            for (int i = 0; i < 3 * CAPACITY; i++) {
                last = Http.withKey(stack.nginxUrl() + scenario.path("/echo/rl" + i), scenario.key().value());
                statuses.add(last.status());
            }

            assertThat(statuses.subList(0, CAPACITY)).containsOnly(200);
            assertThat(statuses.subList(CAPACITY, statuses.size())).containsOnly(429);
            assertThat(last.<String>json("$.code")).isEqualTo("RATE_LIMITED");
            assertThat(last.header("Retry-After")).isPresent();
            assertThat(last.header("X-RateLimit-Limit")).hasValue(String.valueOf(CAPACITY));
            assertThat(last.header("X-RateLimit-Remaining")).hasValue("0");

            List<RequestLogs.Row> rows = RequestLogs.awaitRows(stack, scenario.path("/echo/rl"), 3 * CAPACITY);
            Map<String, Long> allowedByInstance = rows.stream().filter(row -> row.statusCode() == 200)
                    .collect(Collectors.groupingBy(RequestLogs.Row::gatewayInstance, Collectors.counting()));
            Map<String, Long> limitedByInstance = rows.stream().filter(row -> row.statusCode() == 429)
                    .collect(Collectors.groupingBy(RequestLogs.Row::gatewayInstance, Collectors.counting()));
            // Both instances served and both refused: the bucket is shared, not counted per instance.
            assertThat(allowedByInstance.values().stream().mapToLong(Long::longValue).sum()).isEqualTo(CAPACITY);
            assertThat(allowedByInstance).containsOnlyKeys("gateway-1", "gateway-2");
            assertThat(limitedByInstance).containsOnlyKeys("gateway-1", "gateway-2");
            assertThat(rows).filteredOn(row -> row.statusCode() == 429)
                    .allSatisfy(row -> assertThat(row.outcome()).isEqualTo("RATE_LIMITED"));

            // The watcher's own bucket was not drained by the measured client.
            assertThat(Http.withKey(stack.nginxUrl() + scenario.path("/echo/after"), watcherKey.value()).status())
                    .isEqualTo(200);
            admin.deleteQuietly("/api/v1/clients/" + watcher);
        } finally {
            scenario.delete(admin);
        }
    }
}
