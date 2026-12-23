package com.richasingh.apigateway.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.awaitility.Awaitility.await;

import com.richasingh.apigateway.common.event.ConfigChangeType;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

/**
 * End to end: client → gateway → the real demo-backend, started from the jar packaged earlier in the same Maven
 * reactor build ({@code demo.backend.jar}, set by Failsafe) as a separate JVM process on a free port.
 *
 * <p>The test fails, never skips, if the jar is missing, older than the demo-backend sources (a stale artifact), or
 * the backend does not become healthy. The child process is destroyed in {@link AfterAll} and by a JVM shutdown hook,
 * so it is terminated even when tests fail or the test JVM exits abnormally.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class GatewayEndToEndIT extends GatewayIntegrationTestSupport {

    private static final Duration STARTUP_TIMEOUT = Duration.ofSeconds(90);

    private static Process demoBackend;
    private static Thread shutdownHook;
    private static Path demoLog;

    @BeforeAll
    static void startDemoBackend() throws Exception {
        Path jar = requireFreshDemoBackendJar();
        demoLog = Path.of("target", "demo-backend-e2e.log").toAbsolutePath();
        Files.createDirectories(demoLog.getParent());
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        demoBackend = new ProcessBuilder(java.toString(), "-jar", jar.toString(),
                "--server.port=" + DEMO_PORT, "--server.address=127.0.0.1", "--spring.main.banner-mode=off")
                .redirectErrorStream(true)
                .redirectOutput(demoLog.toFile())
                .start();
        shutdownHook = new Thread(GatewayEndToEndIT::destroyDemoBackend, "demo-backend-e2e-cleanup");
        Runtime.getRuntime().addShutdownHook(shutdownHook);
        awaitHealthy();
    }

    @AfterAll
    static void stopDemoBackend() {
        destroyDemoBackend();
        if (shutdownHook != null) {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException ignored) {
                // The JVM is already shutting down; the hook runs anyway.
            }
        }
    }

    @BeforeEach
    void routeToDemoBackend() {
        String demo = "http://127.0.0.1:" + DEMO_PORT;
        givenRoutes(route("demo", "/api/demo", demo).strip(2).retry(true),
                route("demo-slow", "/api/demo-slow", demo).strip(2).responseTimeout(1_000));
    }

    @Test
    @Order(1)
    void forwardsRequestsAndReturnsTheBackendResponse() {
        String requestId = UUID.randomUUID().toString();

        client().get().uri(URI.create(gatewayUrl() + "/api/demo/echo/hello?x=1&y=two%20words"))
                .header("X-Custom", "custom-value")
                .header("X-Client-Id", "spoofed")
                .header("X-Request-Id", requestId)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().contentType(MediaType.APPLICATION_JSON)
                .expectHeader().valueEquals("X-Request-Id", requestId)
                .expectBody()
                .jsonPath("$.method").isEqualTo("GET")
                .jsonPath("$.path").isEqualTo("/echo/hello")
                .jsonPath("$.query").isEqualTo("x=1&y=two%20words")
                .jsonPath("$.headers['x-custom']").isEqualTo("custom-value")
                .jsonPath("$.headers['x-request-id']").isEqualTo(requestId)
                // The demo would report "<present>" for an API key it received; it must receive none.
                .jsonPath("$.headers['x-api-key']").doesNotExist()
                // The spoofed value is replaced by the id of the client the gateway authenticated.
                .jsonPath("$.headers['x-client-id']").isEqualTo(ROUTING_CLIENT_ID.toString());
    }

    @Test
    @Order(2)
    void forwardsMethodsAndBodies() {
        for (String method : List.of("POST", "PUT", "PATCH", "DELETE")) {
            client().method(org.springframework.http.HttpMethod.valueOf(method)).uri("/api/demo/echo/items")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("{\"via\":\"gateway\"}")
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.method").isEqualTo(method)
                    .jsonPath("$.body").isEqualTo("{\"via\":\"gateway\"}")
                    .jsonPath("$.headers['content-type']").isEqualTo("application/json");
        }
    }

    @Test
    @Order(3)
    void ordersResourceWorksThroughTheGateway() {
        EntityExchangeResult<byte[]> created = client().post().uri("/api/demo/orders")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"item\":\"Keyboard\",\"quantity\":2,\"price\":49.90}")
                .exchange()
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.item").isEqualTo("Keyboard")
                .jsonPath("$.quantity").isEqualTo(2)
                .returnResult();
        String location = created.getResponseHeaders().getFirst("Location");
        // Passed through unchanged: the backend's own path, not rewritten to the gateway prefix.
        assertThat(location).matches("/orders/\\d+");
        String id = location.substring("/orders/".length());

        client().get().uri("/api/demo/orders/" + id).exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.id").isEqualTo(Integer.parseInt(id));
        client().delete().uri("/api/demo/orders/" + id).exchange().expectStatus().isNoContent();
        // The backend's own 404 (Problem Details from demo-backend), not the gateway's ROUTE_NOT_FOUND.
        client().get().uri("/api/demo/orders/" + id).exchange()
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.status").isEqualTo(404)
                .jsonPath("$.code").doesNotExist();
    }

    @Test
    @Order(4)
    void backendStatusesAndErrorsArePassedThrough() {
        client().get().uri("/api/demo/status/418").exchange()
                .expectStatus().isEqualTo(418)
                .expectBody().jsonPath("$.status").isEqualTo(418);
        client().get().uri("/api/demo/fail").exchange()
                .expectStatus().isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR)
                .expectBody().jsonPath("$.error").isEqualTo("Simulated backend failure");
    }

    @Test
    @Order(5)
    void aDelayLongerThanTheRouteTimeoutGives504() {
        long start = System.nanoTime();
        client().get().uri("/api/demo-slow/delay/3000").exchange()
                .expectStatus().isEqualTo(HttpStatus.GATEWAY_TIMEOUT)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectBody().jsonPath("$.code").isEqualTo("UPSTREAM_TIMEOUT");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(2_500));
        // A delay within the timeout succeeds on the same route.
        client().get().uri("/api/demo-slow/delay/100").exchange().expectStatus().isOk();
    }

    @Test
    @Order(6)
    void theBackendRedirectIsReturnedNotFollowed() {
        client().get().uri("/api/demo/redirect").exchange()
                .expectStatus().isFound()
                .expectHeader().valueEquals("Location", "http://169.254.169.254/latest/meta-data/")
                .expectBody().isEmpty();
    }

    /** Last: stops the backend and checks the gateway answers 503 instead of hanging or leaking details. */
    @Test
    @Order(6)
    void requestsWithoutAValidKeyNeverReachTheBackend() {
        anonymousClient().get().uri("/api/demo/orders").exchange()
                .expectStatus().isUnauthorized()
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().exists("WWW-Authenticate")
                .expectBody().jsonPath("$.code").isEqualTo("UNAUTHORIZED");
        clientWithKey("agw_" + "A".repeat(43)).get().uri("/api/demo/orders").exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    @Order(6)
    void anAuthenticatedClientWithoutAGrantIsRefused() {
        UUID otherClient = insertClient("e2e-no-grant");
        IssuedKey otherKey = issueKey(otherClient);

        clientWithKey(otherKey.value()).get().uri("/api/demo/orders").exchange()
                .expectStatus().isForbidden()
                .expectBody().jsonPath("$.code").isEqualTo("FORBIDDEN");

        grant(otherClient, "demo");
        publish(ConfigChangeType.ACCESS_CHANGED, otherClient, serviceId("demo"), null, null);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                clientWithKey(otherKey.value()).get().uri("/api/demo/echo/granted").exchange()
                        .expectStatus().isOk()
                        .expectBody().jsonPath("$.headers['x-client-id']").isEqualTo(otherClient.toString()));
    }

    @Test
    @Order(7)
    void aStoppedBackendGives503() {
        destroyDemoBackend();

        EntityExchangeResult<byte[]> result = client().get().uri("/api/demo/echo/after-stop").exchange()
                .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectBody().jsonPath("$.code").isEqualTo("UPSTREAM_UNAVAILABLE")
                .returnResult();
        String body = new String(result.getResponseBody(), StandardCharsets.UTF_8);
        assertThat(body).doesNotContain(String.valueOf(DEMO_PORT)).doesNotContain("127.0.0.1")
                .doesNotContain("Exception");
    }

    // ----- Process management -----

    /**
     * The jar Maven just packaged. It must exist and be at least as new as every demo-backend source file and its
     * POM; otherwise it was not built from the current sources, and testing it would prove nothing.
     */
    private static Path requireFreshDemoBackendJar() throws IOException {
        String property = System.getProperty("demo.backend.jar");
        if (property == null || property.isBlank()) {
            fail("System property demo.backend.jar is not set. Run the integration tests through Maven "
                    + "(.\\mvnw.cmd verify from the project root), which packages demo-backend first.");
        }
        Path jar = Path.of(property).toAbsolutePath().normalize();
        if (!Files.isRegularFile(jar)) {
            fail("demo-backend jar not found at " + jar + ". Build the whole project from the root "
                    + "(.\\mvnw.cmd verify) so demo-backend is packaged before gateway-service is tested.");
        }
        Path module = jar.getParent().getParent();
        FileTime jarTime = Files.getLastModifiedTime(jar);
        Optional<Path> newer;
        try (Stream<Path> files = Stream.concat(Stream.of(module.resolve("pom.xml")),
                Files.walk(module.resolve("src").resolve("main")))) {
            newer = files.filter(Files::isRegularFile)
                    .filter(file -> {
                        try {
                            return Files.getLastModifiedTime(file).compareTo(jarTime) > 0;
                        } catch (IOException ex) {
                            throw new UncheckedIOException(ex);
                        }
                    })
                    .findFirst();
        }
        if (newer.isPresent()) {
            fail("Stale demo-backend jar: " + newer.get() + " is newer than " + jar
                    + ". Rebuild from the project root (.\\mvnw.cmd verify).");
        }
        return jar;
    }

    private static void awaitHealthy() throws InterruptedException {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        HttpRequest health = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + DEMO_PORT + "/actuator/health"))
                .timeout(Duration.ofSeconds(2)).GET().build();
        long deadline = System.nanoTime() + STARTUP_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (!demoBackend.isAlive()) {
                fail("demo-backend exited during startup with code " + demoBackend.exitValue()
                        + ". Output:\n" + tailOfLog());
            }
            try {
                HttpResponse<String> response = http.send(health, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200 && response.body().contains("\"UP\"")) {
                    return;
                }
            } catch (IOException notReadyYet) {
                // Not listening yet.
            }
            Thread.sleep(250);
        }
        destroyDemoBackend();
        fail("demo-backend did not become healthy within " + STARTUP_TIMEOUT + ". Output:\n" + tailOfLog());
    }

    private static synchronized void destroyDemoBackend() {
        Process process = demoBackend;
        if (process == null || !process.isAlive()) {
            return;
        }
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroy();
        try {
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            }
        } catch (InterruptedException ex) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }

    private static String tailOfLog() {
        try {
            List<String> lines = Files.readAllLines(demoLog, StandardCharsets.UTF_8);
            return String.join("\n", lines.subList(Math.max(0, lines.size() - 40), lines.size()));
        } catch (IOException ex) {
            return "(log not readable: " + ex.getClass().getSimpleName() + ")";
        }
    }
}
