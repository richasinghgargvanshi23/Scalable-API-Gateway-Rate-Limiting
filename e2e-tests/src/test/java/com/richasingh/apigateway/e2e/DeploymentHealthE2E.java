package com.richasingh.apigateway.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.e2e.support.ComposeStack;
import com.richasingh.apigateway.e2e.support.Docker;
import com.richasingh.apigateway.e2e.support.StackTestBase;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;

/** (12) The deployment as started: every service healthy, hardened, and only the two intended host ports. */
@Order(1)
class DeploymentHealthE2E extends StackTestBase {

    private static final Map<String, String> USERS = Map.of(
            "postgres", "999:999", "redis", "999:999", "admin-service", "10001:10001", "demo-backend", "10001:10001",
            "gateway-1", "10001:10001", "gateway-2", "10001:10001", "nginx", "101:101");

    @Test
    void everyLongRunningServiceIsHealthyAndTheGrantsJobSucceeded() {
        for (String service : ComposeStack.LONG_RUNNING) {
            assertThat(stack.health(service)).as(service).isEqualTo("healthy");
        }
        assertThat(stack.inspect("db-grants", "{{.State.Status}} {{.State.ExitCode}}")).isEqualTo("exited 0");
    }

    @Test
    void everyServiceRunsAsItsNonRootUserWithAReadOnlyRootAndNoCapabilities() {
        for (String service : ComposeStack.LONG_RUNNING) {
            String state = stack.inspect(service, "{{.Config.User}} {{.HostConfig.ReadonlyRootfs}} "
                    + "{{.HostConfig.CapDrop}} {{.HostConfig.SecurityOpt}} {{.HostConfig.Privileged}}");
            assertThat(state).as(service)
                    .isEqualTo(USERS.get(service) + " true [ALL] [no-new-privileges:true] false");
            String pid1User = stack.exec(service, null, "sh", "-c", "id -u").orFail("id").text();
            assertThat(pid1User).as(service + " process user").isNotEqualTo("0");
        }
    }

    @Test
    void onlyNginxAndTheAdminApiArePublishedAndOnlyOnLoopback() {
        String ports = Docker.run(List.of("docker", "ps", "--filter",
                "label=com.docker.compose.project=" + ComposeStack.PROJECT, "--format", "{{.Names}} {{.Ports}}"))
                .orFail("docker ps").output();
        TreeSet<String> found = new TreeSet<>();
        for (String line : ports.lines().toList()) {
            Matcher m = Pattern.compile("([0-9.]+|\\[::]):(\\d+)->(\\d+)/tcp").matcher(line);
            while (m.find()) {
                found.add(line.substring(0, line.indexOf(' ')) + " " + m.group(1) + ":" + m.group(2) + "->"
                        + m.group(3));
            }
        }
        assertThat(found).containsExactly(
                ComposeStack.container("admin-service") + " 127.0.0.1:" + ComposeStack.ADMIN_PORT + "->8081",
                ComposeStack.container("nginx") + " 127.0.0.1:" + ComposeStack.NGINX_PORT + "->8080");
    }

    @Test
    void readinessAndLivenessProbesAnswerUpWithoutDetails() {
        for (String service : List.of("gateway-1", "gateway-2", "admin-service")) {
            for (String probe : List.of("/actuator/health/readiness", "/actuator/health/liveness")) {
                String[] response = stack.management(service, probe, false).orFail(service + probe).text()
                        .split("\n");
                assertThat(response[response.length - 1]).as(service + probe).isEqualTo("200");
                assertThat(response[0]).as(service + probe).isEqualTo("{\"status\":\"UP\"}");
            }
        }
        assertThat(stack.exec("nginx", null, "wget", "-q", "-O", "-", "http://127.0.0.1:8079/healthz")
                .orFail("nginx health").text()).isEqualTo("ok");
    }

    @Test
    void detailedHealthAndMetricsNeedTheManagementToken() {
        for (String service : List.of("gateway-1", "admin-service")) {
            String anonymous = stack.management(service, "/actuator/health", false).orFail(service).text();
            assertThat(anonymous).as(service).doesNotContain("components").doesNotContain("db")
                    .doesNotContain("redis");
            String withToken = stack.management(service, "/actuator/health", true).orFail(service).text();
            assertThat(withToken).as(service).contains("\"components\"").endsWith("200");
            assertThat(stack.management(service, "/actuator/prometheus", false).orFail(service).text())
                    .as(service).endsWith("401");
            assertThat(stack.management(service, "/actuator/prometheus", true).orFail(service).text())
                    .as(service).contains("jvm_").endsWith("200");
        }
    }
}
