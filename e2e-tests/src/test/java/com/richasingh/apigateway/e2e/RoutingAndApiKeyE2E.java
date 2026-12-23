package com.richasingh.apigateway.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.richasingh.apigateway.e2e.support.AdminApi;
import com.richasingh.apigateway.e2e.support.ComposeStack;
import com.richasingh.apigateway.e2e.support.Http;
import com.richasingh.apigateway.e2e.support.Json;
import com.richasingh.apigateway.e2e.support.RequestLogs;
import com.richasingh.apigateway.e2e.support.Scenario;
import com.richasingh.apigateway.e2e.support.StackTestBase;
import java.time.Duration;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;

/**
 * (2) Backend registration and route configuration, (3) API-key creation, authentication and revocation, (4) requests
 * through Nginx to both gateway instances.
 */
@Order(3)
class RoutingAndApiKeyE2E extends StackTestBase {

    @Test
    void aRegisteredServiceIsRoutedThroughNginxToTheBackend() {
        Scenario scenario = Scenario.create(admin, client, "route");
        try {
            Http.Response response = Http.withKey(stack.nginxUrl() + scenario.path("/echo/hello?x=1"),
                    scenario.key().value());

            assertThat(response.status()).isEqualTo(200);
            assertThat(response.<String>json("$.path")).isEqualTo("/echo/hello");
            assertThat(response.<String>json("$.query")).isEqualTo("x=1");
            Map<String, Object> headers = response.json("$.headers");
            assertThat(headers).containsEntry("x-client-id", scenario.clientId()).containsKey("x-request-id")
                    .doesNotContainKey("x-api-key");
        } finally {
            scenario.delete(admin);
        }
    }

    @Test
    void nginxSpreadsRequestsOverBothGatewayInstances() {
        Scenario scenario = Scenario.create(admin, client, "spread");
        try {
            for (int i = 0; i < 20; i++) {
                assertThat(Http.withKey(stack.nginxUrl() + scenario.path("/echo/lb" + i), scenario.key().value())
                        .status()).isEqualTo(200);
            }
            Map<String, Long> byInstance = RequestLogs.awaitRows(stack, scenario.path("/echo/lb"), 20).stream()
                    .collect(Collectors.groupingBy(RequestLogs.Row::gatewayInstance, Collectors.counting()));

            assertThat(byInstance).containsOnlyKeys("gateway-1", "gateway-2");
            assertThat(byInstance.values()).allSatisfy(count -> assertThat(count).isGreaterThanOrEqualTo(5));
        } finally {
            scenario.delete(admin);
        }
    }

    @Test
    void requestsWithoutAValidKeyOrGrantAreRefused() {
        Scenario scenario = Scenario.create(admin, client, "authn");
        String other = admin.createService("e2e no grant " + scenario.suffix(), "e2e-ng-" + scenario.suffix(),
                "/api/e2e-ng-" + scenario.suffix());
        try {
            String unknownKey = "agw_" + "A".repeat(43);
            assertThat(problem(Http.get(stack.nginxUrl() + scenario.path("/echo"), Map.of())))
                    .isEqualTo("401 UNAUTHORIZED");
            assertThat(problem(Http.withKey(stack.nginxUrl() + scenario.path("/echo"), "not-a-key")))
                    .isEqualTo("401 UNAUTHORIZED");
            assertThat(problem(Http.withKey(stack.nginxUrl() + scenario.path("/echo"), unknownKey)))
                    .isEqualTo("401 UNAUTHORIZED");
            // A valid key, but its client has no grant for this service.
            await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(250)).until(() -> Http.withKey(
                    stack.nginxUrl() + "/api/e2e-ng-" + scenario.suffix() + "/echo", scenario.key().value())
                    .status() == 403);
            assertThat(problem(Http.withKey(stack.nginxUrl() + "/api/e2e-ng-" + scenario.suffix() + "/echo",
                    scenario.key().value()))).isEqualTo("403 FORBIDDEN");
            assertThat(problem(Http.withKey(stack.nginxUrl() + "/api/no-such-route-" + scenario.suffix(),
                    scenario.key().value()))).isEqualTo("404 ROUTE_NOT_FOUND");
        } finally {
            admin.deleteQuietly("/api/v1/backend-services/" + other);
            scenario.delete(admin);
        }
    }

    @Test
    void aRevokedKeyIsRefusedByBothGatewaysAndANewKeyWorks() {
        Scenario scenario = Scenario.create(admin, client, "revoke");
        try {
            admin.revoke(scenario.clientId(), scenario.key().id());
            for (int instance = 1; instance <= 2; instance++) {
                String url = viaGateway(instance, scenario.path("/echo"));
                await("gateway-" + instance + " refuses the revoked key").atMost(Duration.ofSeconds(30))
                        .pollInterval(Duration.ofMillis(250))
                        .until(() -> client.status(scenario.key().value(), url) == 401);
            }
            AdminApi.ApiKey replacement = admin.createKey(scenario.clientId());
            await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(250)).until(() -> Http.withKey(
                    stack.nginxUrl() + scenario.path("/echo"), replacement.value()).status() == 200);
            assertThat(Http.withKey(stack.nginxUrl() + scenario.path("/echo"), scenario.key().value()).status())
                    .isEqualTo(401);
        } finally {
            scenario.delete(admin);
        }
    }

    @Test
    void aDeletedServiceStopsBeingRoutedOnBothGateways() {
        Scenario scenario = Scenario.create(admin, client, "delete");
        admin.deleteQuietly("/api/v1/backend-services/" + scenario.serviceId());
        try {
            for (int instance = 1; instance <= 2; instance++) {
                String url = viaGateway(instance, scenario.path("/echo"));
                await("gateway-" + instance + " drops the route").atMost(Duration.ofSeconds(30))
                        .pollInterval(Duration.ofMillis(250))
                        .until(() -> client.status(scenario.key().value(), url) == 404);
            }
        } finally {
            scenario.delete(admin);
        }
    }

    @Test
    void aBackendOutsideTheAllowedNetworkCannotBeRegistered() {
        String[] targets = {"http://" + ComposeStack.DATA_NET + ".2:5432", "http://postgres:5432",
                "http://" + ComposeStack.BACKEND_NET + ".11:8090", "http://169.254.169.254:8090",
                "http://" + ComposeStack.DEMO_BACKEND_IP + ":9090"};
        for (String target : targets) {
            String id = Long.toHexString(System.nanoTime());
            Http.Response response = admin.post("/api/v1/backend-services", Json.obj("name", "e2e ssrf " + id,
                    "routeId", "e2e-ssrf-" + id, "pathPrefix", "/api/e2e-ssrf-" + id, "targetUri", target));
            assertThat(response.status()).as(target).isEqualTo(400);
        }
    }

    private static String problem(Http.Response response) {
        assertThat(response.header("Content-Type")).hasValueSatisfying(
                type -> assertThat(type).startsWith("application/problem+json"));
        return response.status() + " " + response.json("$.code");
    }
}
