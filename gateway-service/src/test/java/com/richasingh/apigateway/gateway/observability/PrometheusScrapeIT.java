package com.richasingh.apigateway.gateway.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.richasingh.apigateway.gateway.routing.GatewayIntegrationTestSupport;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;

/**
 * A real Prometheus server (container) scraping the gateway's management port, as it would in production: with the
 * token from a credentials file it scrapes successfully and stores the gateway metrics; with a wrong token or none
 * the target is down with 401; and the scrapes themselves never count as gateway requests.
 */
class PrometheusScrapeIT extends GatewayIntegrationTestSupport {

    static final DockerImageName PROMETHEUS = DockerImageName.parse("prom/prometheus:v3.17.0");

    @Autowired
    private MeterRegistry registry;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Test
    void prometheusScrapesTheManagementPortOnlyWithTheToken() {
        String route = "prometheus-it";
        givenRoutes(route(route, "/api/" + route, STUB.baseUrl()).strip(2));
        deleteAllPolicies();
        rateLimitsChanged(null, null);
        STUB.reset();
        for (int i = 0; i < 3; i++) {
            client().get().uri("/api/" + route + "/echo").exchange().expectStatus().isOk();
        }

        Testcontainers.exposeHostPorts(managementPort);
        String target = "host.testcontainers.internal:" + managementPort;
        String config = """
                global:
                  scrape_interval: 1s
                  scrape_timeout: 1s
                scrape_configs:
                  - job_name: gateway
                    metrics_path: /actuator/prometheus
                    authorization:
                      type: Bearer
                      credentials_file: /etc/prometheus/gateway-token
                    static_configs:
                      - targets: ['%1$s']
                  - job_name: gateway-wrong-token
                    metrics_path: /actuator/prometheus
                    authorization:
                      type: Bearer
                      credentials: d3JvbmctdG9rZW4td3JvbmctdG9rZW4td3JvbmctdG9rZW4tMTI=
                    static_configs:
                      - targets: ['%1$s']
                  - job_name: gateway-no-token
                    metrics_path: /actuator/prometheus
                    static_configs:
                      - targets: ['%1$s']
                """.formatted(target);

        try (GenericContainer<?> prometheus = new GenericContainer<>(PROMETHEUS)
                .withExposedPorts(9090)
                .withAccessToHost(true)
                .withCopyToContainer(Transferable.of(config), "/etc/prometheus/prometheus.yml")
                .withCopyToContainer(Transferable.of(TEST_MANAGEMENT_TOKEN), "/etc/prometheus/gateway-token")
                .waitingFor(Wait.forHttp("/-/ready").forPort(9090).forStatusCode(200))
                .withStartupTimeout(Duration.ofSeconds(60))) {
            prometheus.start();
            String api = "http://" + prometheus.getHost() + ":" + prometheus.getMappedPort(9090);
            double requestsBefore = requestCount();

            // Every job has been scraped at least once: the token job is up, the other two are refused with 401.
            await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
                Map<String, JsonNode> targets = targetsByJob(api);
                assertThat(targets).containsOnlyKeys("gateway", "gateway-wrong-token", "gateway-no-token");
                assertThat(targets.get("gateway").path("health").asString()).isEqualTo("up");
                assertThat(targets.get("gateway").path("lastError").asString()).isEmpty();
                for (String refused : new String[] {"gateway-wrong-token", "gateway-no-token"}) {
                    assertThat(targets.get(refused).path("health").asString()).as(refused).isEqualTo("down");
                    assertThat(targets.get(refused).path("lastError").asString()).as(refused).contains("401");
                }
            });

            // The stored series: the route's requests with their bounded labels, and the static application tag.
            await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
                JsonNode result = query(api, "gateway_requests_seconds_count{job=\"gateway\",route=\"" + route
                        + "\",outcome=\"SUCCESS\"}");
                assertThat(result.size()).isEqualTo(1);
                JsonNode metric = result.get(0).path("metric");
                assertThat(metric.path("application").asString()).isEqualTo("gateway-service");
                assertThat(metric.path("method").asString()).isEqualTo("GET");
                assertThat(metric.path("status_class").asString()).isEqualTo("2xx");
                assertThat(Double.parseDouble(result.get(0).path("value").get(1).asString())).isEqualTo(3);
            });
            assertThat(query(api, "gateway_routes_active{job=\"gateway\"}").get(0).path("value").get(1).asString())
                    .isEqualTo("1");
            assertThat(query(api, "up{job=\"gateway-wrong-token\"}").get(0).path("value").get(1).asString())
                    .isEqualTo("0");

            // At least five scrapes later, the gateway has counted no extra request: scrapes are not API traffic.
            await().atMost(Duration.ofSeconds(30)).until(() ->
                    query(api, "count_over_time(up{job=\"gateway\"}[1m])").get(0).path("value").get(1)
                            .asDouble() >= 5);
            assertThat(requestCount()).isEqualTo(requestsBefore);
        }
    }

    private Map<String, JsonNode> targetsByJob(String api) {
        Map<String, JsonNode> byJob = new HashMap<>();
        for (JsonNode target : get(api + "/api/v1/targets?state=active").path("data").path("activeTargets")) {
            byJob.put(target.path("labels").path("job").asString(), target);
        }
        return byJob;
    }

    private JsonNode query(String api, String promql) {
        JsonNode body = get(api + "/api/v1/query?query=" + URLEncoder.encode(promql, StandardCharsets.UTF_8));
        assertThat(body.path("status").asString()).isEqualTo("success");
        return body.path("data").path("result");
    }

    private JsonNode get(String url) {
        try {
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            return json.readTree(response.body());
        } catch (IOException ex) {
            throw new AssertionError("Prometheus API call failed: " + url, ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted", ex);
        }
    }

    private double requestCount() {
        return registry.find(GatewayMetrics.REQUESTS).timers().stream().mapToDouble(Timer::count).sum();
    }
}
