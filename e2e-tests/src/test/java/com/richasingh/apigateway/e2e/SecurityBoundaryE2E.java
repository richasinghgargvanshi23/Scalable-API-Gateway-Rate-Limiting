package com.richasingh.apigateway.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.e2e.support.ComposeStack;
import com.richasingh.apigateway.e2e.support.Docker;
import com.richasingh.apigateway.e2e.support.Http;
import com.richasingh.apigateway.e2e.support.RequestLogs;
import com.richasingh.apigateway.e2e.support.Scenario;
import com.richasingh.apigateway.e2e.support.StackTestBase;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;

/**
 * (11) Security boundaries: management endpoints out of reach, network isolation by actual connection attempts,
 * forwarded headers trusted only from Nginx, and least privilege for the gateway's database role and Redis.
 */
@Order(7)
class SecurityBoundaryE2E extends StackTestBase {

    private static final String POSTGRES = ComposeStack.DATA_NET;
    private static final String INTERNET = "1.1.1.1";

    @Test
    void actuatorIsNotServedThroughNginx() {
        for (String path : List.of("/actuator", "/actuator/health", "/actuator/prometheus", "/actuator/env")) {
            assertThat(Http.get(stack.nginxUrl() + path, Map.of()).status()).as(path).isEqualTo(404);
        }
    }

    @Test
    void managementPortsAreReachableOnlyInsideTheirOwnContainer() {
        // From an outside client on the edge network, from Nginx and from demo-backend.
        for (String target : List.of(ComposeStack.GATEWAY_1_IP + ":9080", ComposeStack.GATEWAY_2_IP + ":9080",
                ComposeStack.ADMIN_IP + ":9081", ComposeStack.NGINX_IP + ":8079")) {
            String[] hostPort = target.split(":");
            assertThat(client.connects(hostPort[0], Integer.parseInt(hostPort[1]))).as("probe -> " + target)
                    .isFalse();
            assertThat(nginxConnects(hostPort[0], Integer.parseInt(hostPort[1]))).as("nginx -> " + target).isFalse();
        }
        assertThat(bash("demo-backend", ipOf("gateway-1", "backend"), 9080)).isFalse();
        // The gateways' management servers still answer inside their containers (their own healthcheck uses it).
        assertThat(stack.management("gateway-1", "/actuator/health/readiness", false).text()).endsWith("200");
    }

    @Test
    void nginxReachesOnlyTheGatewaysApiPorts() {
        assertThat(nginxConnects(ComposeStack.GATEWAY_1_IP, 8080)).isTrue();
        assertThat(nginxConnects(ComposeStack.GATEWAY_2_IP, 8080)).isTrue();
        assertThat(nginxConnects(ComposeStack.DEMO_BACKEND_IP, 8090)).isFalse();
        assertThat(nginxConnects(ipOf("postgres", "data"), 5432)).isFalse();
        assertThat(nginxConnects(ipOf("redis", "data"), 6379)).isFalse();
    }

    @Test
    void demoBackendIsIsolatedOnTheInternalBackendNetwork() {
        assertThat(bash("demo-backend", ipOf("postgres", "data"), 5432)).isFalse();
        assertThat(bash("demo-backend", ipOf("redis", "data"), 6379)).isFalse();
        assertThat(bash("demo-backend", ComposeStack.ADMIN_IP, 8081)).isFalse();
        assertThat(bash("demo-backend", ComposeStack.GATEWAY_1_IP, 8080)).isFalse();
        // The gateways' API listens only on their edge address, so not on their backend-network address.
        assertThat(bash("demo-backend", ipOf("gateway-1", "backend"), 8080)).isFalse();
        assertThat(bash("demo-backend", INTERNET, 443)).isFalse();
    }

    @Test
    void dataServicesAndTheAdminCannotReachUnrelatedNetworks() {
        for (String service : List.of("postgres", "redis")) {
            assertThat(bash(service, INTERNET, 443)).as(service + " -> internet").isFalse();
            assertThat(bash(service, ComposeStack.DEMO_BACKEND_IP, 8090)).as(service + " -> demo-backend").isFalse();
            // The API ports do not listen on the data network.
            assertThat(bash(service, ipOf("gateway-1", "data"), 8080)).as(service + " -> gateway API").isFalse();
            assertThat(bash(service, ipOf("admin-service", "data"), 8081)).as(service + " -> admin API").isFalse();
        }
        assertThat(bash("admin-service", ComposeStack.DEMO_BACKEND_IP, 8090)).as("admin -> demo-backend").isFalse();
        // What must work: the gateways reach the backend, PostgreSQL and Redis.
        assertThat(bash("gateway-1", ComposeStack.DEMO_BACKEND_IP, 8090)).isTrue();
        assertThat(bash("gateway-1", ipOf("postgres", "data"), 5432)).isTrue();
        assertThat(bash("gateway-1", ipOf("redis", "data"), 6379)).isTrue();
    }

    @Test
    void forwardedForIsTrustedOnlyFromNginx() {
        Scenario scenario = Scenario.create(admin, client, "xff");
        try {
            String key = scenario.key().value();
            // Through Nginx with a forged header, and directly to a gateway with a forged header.
            assertThat(client.status(key, viaNginx(scenario.path("/echo/via-nginx")),
                    "X-Forwarded-For: 203.0.113.10")).isEqualTo(200);
            assertThat(client.status(key, viaGateway(2, scenario.path("/echo/direct")),
                    "X-Forwarded-For: 203.0.113.11")).isEqualTo(200);

            List<RequestLogs.Row> rows = RequestLogs.awaitRows(stack, scenario.prefix(),
                    row -> row.path().contains("/echo/via-nginx") || row.path().contains("/echo/direct"), 2);
            assertThat(rows).extracting(RequestLogs.Row::clientIp).containsOnly(client.ip());
            // The gateways forward no X-Forwarded-* or Forwarded header to the backend.
            String echo = client.get(key, viaNginx(scenario.path("/echo/headers")), "X-Forwarded-For: 203.0.113.12",
                    "Forwarded: for=192.0.2.1", "X-Forwarded-Host: evil.example", "X-Real-IP: 192.0.2.2");
            assertThat(echo.toLowerCase()).doesNotContain("x-forwarded").doesNotContain("\"forwarded\"")
                    .doesNotContain("x-real-ip").doesNotContain("203.0.113.12").doesNotContain("evil.example");
        } finally {
            scenario.delete(admin);
        }
    }

    @Test
    void theGatewayDatabaseRoleCanOnlyReadConfigurationAndInsertLogs() {
        assertThat(stack.sqlAsGateway("SELECT count(*) FROM backend_services").ok()).isTrue();
        for (String forbidden : List.of("SELECT count(*) FROM admin_users", "SELECT path FROM request_logs",
                "UPDATE api_keys SET status = status", "DELETE FROM request_logs", "DELETE FROM clients",
                "CREATE TABLE e2e_gateway_owned (x int)", "DROP TABLE request_logs")) {
            Docker.Result result = stack.sqlAsGateway(forbidden);
            assertThat(result.ok()).as(forbidden).isFalse();
            assertThat(result.output()).as(forbidden).containsAnyOf("permission denied", "must be owner");
        }
    }

    @Test
    void redisRefusesUnauthenticatedAndAdministrativeCommands() {
        String noPassword = stack.exec("redis", null, "redis-cli", "-h", "127.0.0.1", "PING").output();
        assertThat(noPassword).contains("NOAUTH");
        for (String command : List.of("FLUSHALL", "CONFIG GET maxmemory", "KEYS *", "ACL LIST", "SHUTDOWN")) {
            assertThat(stack.redis(command.split(" "))).as(command).contains("NOPERM");
        }
        assertThat(stack.redis("GET", "outside-the-apigw-prefix")).contains("NOPERM");
    }

    private static boolean nginxConnects(String host, int port) {
        return stack.exec("nginx", null, "nc", "-z", "-w", "3", host, String.valueOf(port)).ok();
    }

    private static boolean bash(String service, String host, int port) {
        return stack.exec(service, null, "bash", "-c",
                "timeout 3 bash -c 'exec 3<>/dev/tcp/" + host + "/" + port + "' 2>/dev/null").ok();
    }

    private static String ipOf(String service, String network) {
        return ComposeStack.address(ComposeStack.container(service), network);
    }
}
