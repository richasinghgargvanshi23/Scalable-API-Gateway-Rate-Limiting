package com.richasingh.apigateway.gateway.auth;

import static org.assertj.core.api.Assertions.fail;

import com.richasingh.apigateway.gateway.routing.GatewayIntegrationTestSupport;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * A second gateway instance for multi-instance tests: the gateway jar packaged by the current build, run as its own
 * JVM process, exactly as it is deployed. Secrets are passed as environment variables, never as arguments.
 *
 * <p>The instance's management server listens on its own free port on 127.0.0.1, with the test management token;
 * startup waits for its readiness probe. Fails clearly (never skips) if the jar is missing or older than the compiled
 * classes, or if the instance does not become ready. The process and its children are always destroyed by {@link #close()}, and by a shutdown hook
 * if the test JVM ends first.
 */
final class GatewayInstanceProcess implements AutoCloseable {

    private static final Duration STARTUP_TIMEOUT = Duration.ofSeconds(90);
    private static final Path TARGET = Path.of("target");

    private final Process process;
    private final Thread shutdownHook;
    private final int port;
    private final int managementPort;
    private final Path log;

    private GatewayInstanceProcess(Process process, int port, int managementPort, Path log) {
        this.process = process;
        this.port = port;
        this.managementPort = managementPort;
        this.log = log;
        this.shutdownHook = new Thread(this::destroy);
        Runtime.getRuntime().addShutdownHook(shutdownHook);
    }

    /**
     * @param environment secrets and connection settings, as environment variables
     * @param arguments   further {@code --property=value} arguments
     */
    static GatewayInstanceProcess start(String name, Map<String, String> environment, List<String> arguments) {
        Path jar = freshGatewayJar();
        int port = freePort();
        int managementPort = freePort();
        Path log = TARGET.resolve(name + ".log");
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                // The test JVM's zone (Asia/Kolkata from the build): PostgreSQL 18 rejects Windows' legacy default
                // Asia/Calcutta, which the drivers send when connecting.
                "-Duser.timezone=" + TimeZone.getDefault().getID(),
                "-jar", jar.toString(),
                "--server.port=" + port, "--server.address=127.0.0.1", "--spring.main.banner-mode=off",
                "--management.server.port=" + managementPort, "--management.server.address=127.0.0.1"));
        command.addAll(arguments);
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(log.toFile());
        Map<String, String> env = new HashMap<>(environment);
        env.putIfAbsent("GATEWAY_MANAGEMENT_TOKEN", GatewayIntegrationTestSupport.TEST_MANAGEMENT_TOKEN);
        builder.environment().putAll(env);
        GatewayInstanceProcess instance;
        try {
            instance = new GatewayInstanceProcess(builder.start(), port, managementPort, log);
        } catch (IOException ex) {
            throw new UncheckedIOException("Could not start " + jar, ex);
        }
        try {
            instance.awaitHealthy();
        } catch (RuntimeException | Error ex) {
            instance.close();
            throw ex;
        }
        return instance;
    }

    String baseUrl() {
        return "http://127.0.0.1:" + port;
    }

    private void awaitHealthy() {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        HttpRequest health = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + managementPort + "/actuator/health/readiness"))
                .timeout(Duration.ofSeconds(2)).GET().build();
        long deadline = System.nanoTime() + STARTUP_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (!process.isAlive()) {
                fail("Gateway instance exited during startup with code " + process.exitValue() + "\n" + logTail());
            }
            try {
                if (http.send(health, HttpResponse.BodyHandlers.discarding()).statusCode() == 200) {
                    return;
                }
            } catch (IOException ex) {
                // Not listening yet.
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                fail("Interrupted while waiting for the gateway instance");
            }
            sleep(250);
        }
        fail("Gateway instance was not ready within " + STARTUP_TIMEOUT + "\n" + logTail());
    }

    /** The gateway jar of this build; refuses a jar older than the compiled classes (a stale artifact). */
    private static Path freshGatewayJar() {
        Path jar;
        try (Stream<Path> files = Files.list(TARGET)) {
            jar = files.filter(file -> file.getFileName().toString().matches("gateway-service-.+\\.jar"))
                    .filter(file -> !file.getFileName().toString().matches(".*-(sources|javadoc|tests)\\.jar"))
                    .findFirst()
                    .orElse(null);
        } catch (IOException ex) {
            jar = null;
        }
        if (jar == null) {
            fail("No packaged gateway jar in " + TARGET.toAbsolutePath()
                    + ". Run the integration tests through Maven (.\\mvnw.cmd verify), which packages it first.");
        }
        FileTime jarTime = lastModified(jar);
        Optional<Path> newer;
        try (Stream<Path> classes = Files.walk(TARGET.resolve("classes"))) {
            newer = classes.filter(Files::isRegularFile)
                    .filter(file -> lastModified(file).compareTo(jarTime) > 0)
                    .findFirst();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        if (newer.isPresent()) {
            fail("Stale gateway jar: " + newer.get() + " is newer than " + jar + ". Rebuild with .\\mvnw.cmd verify.");
        }
        return jar;
    }

    private String logTail() {
        try {
            List<String> lines = Files.readAllLines(log);
            return String.join("\n", lines.subList(Math.max(0, lines.size() - 60), lines.size()));
        } catch (IOException ex) {
            return "(no log: " + ex.getMessage() + ")";
        }
    }

    @Override
    public void close() {
        destroy();
        try {
            Runtime.getRuntime().removeShutdownHook(shutdownHook);
        } catch (IllegalStateException ex) {
            // The JVM is already shutting down.
        }
    }

    private synchronized void destroy() {
        if (!process.isAlive()) {
            return;
        }
        process.descendants().forEach(ProcessHandle::destroy);
        process.destroy();
        try {
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    private static FileTime lastModified(Path file) {
        try {
            return Files.getLastModifiedTime(file);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
