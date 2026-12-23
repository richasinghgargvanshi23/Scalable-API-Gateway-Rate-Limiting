package com.richasingh.apigateway.e2e.support;

import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * The deployment under test: {@code deploy/compose.yml} started with the {@code docker compose} CLI as its own
 * project, {@value #PROJECT}, so it never touches a stack you run yourself. Its own subnets, fixed addresses, host
 * ports ({@value #NGINX_PORT} for Nginx, {@value #ADMIN_PORT} for admin-service) and image tag {@code e2e} are
 * passed in a generated env file that names only the secrets folder, never a secret.
 *
 * <p>Started once per test run ({@link StackExtension}) and removed afterwards with {@code down -v}, including its
 * volumes, its probe containers and its {@code e2e} images. With {@code -De2e.keep=true} it is left running.
 */
public final class ComposeStack implements AutoCloseable {

    public static final String PROJECT = "apigw-e2e";
    public static final int NGINX_PORT = 18080;
    public static final int ADMIN_PORT = 18081;
    public static final String EDGE_NET = "172.30.110";
    public static final String BACKEND_NET = "172.30.120";
    public static final String DATA_NET = "172.30.130";
    public static final String NGINX_IP = EDGE_NET + ".10";
    public static final String GATEWAY_1_IP = EDGE_NET + ".11";
    public static final String GATEWAY_2_IP = EDGE_NET + ".12";
    public static final String ADMIN_IP = EDGE_NET + ".20";
    public static final String DEMO_BACKEND_IP = BACKEND_NET + ".10";
    public static final String IMAGE_TAG = "e2e";
    public static final List<String> LONG_RUNNING =
            List.of("postgres", "redis", "admin-service", "demo-backend", "gateway-1", "gateway-2", "nginx");

    private final Path composeDir;
    private final Path envFile;
    private final List<String> probes = new ArrayList<>();
    private final java.util.Map<String, Probe> sharedProbes = new java.util.concurrent.ConcurrentHashMap<>();

    private ComposeStack(Path composeDir, Path envFile) {
        this.composeDir = composeDir;
        this.envFile = envFile;
    }

    /** Builds the images from the packaged jars and starts the stack; waits until every healthcheck passes. */
    static ComposeStack start() {
        Path composeDir = Path.of(required("e2e.compose.dir")).toAbsolutePath().normalize();
        for (String module : List.of("gateway", "admin", "demo")) {
            checkJar(Path.of(required("e2e." + module + ".jar")).toAbsolutePath().normalize());
        }
        Path secrets = Secrets.directory(composeDir);
        Path envFile = Path.of("target", "e2e.env").toAbsolutePath();
        writeEnvFile(envFile, secrets);
        ComposeStack stack = new ComposeStack(composeDir, envFile);

        log("removing any leftover " + PROJECT + " stack");
        stack.removeProbes();
        stack.compose(Duration.ofMinutes(3), "down", "-v", "--remove-orphans", "--timeout", "30");
        log("building images (tag " + IMAGE_TAG + ") and starting " + PROJECT + "; waiting for every healthcheck");
        Docker.Result up = stack.compose(Duration.ofMinutes(15), "up", "-d", "--build", "--wait", "--wait-timeout", "600");
        if (!up.ok()) {
            String state = stack.compose(Duration.ofMinutes(1), "ps", "-a").output();
            stack.close();
            throw new AssertionError("docker compose up failed (exit " + up.exitCode() + "):\n"
                    + Secrets.redact(Docker.tail(up.output())) + "\n" + Secrets.redact(state));
        }
        log("stack is up");
        return stack;
    }

    /** Container name of a Compose service of this project. */
    public static String container(String service) {
        return PROJECT + "-" + service + "-1";
    }

    public String nginxUrl() {
        return "http://127.0.0.1:" + NGINX_PORT;
    }

    public String adminUrl() {
        return "http://127.0.0.1:" + ADMIN_PORT;
    }

    /** {@code docker compose} with this project's name, file and env file. */
    public Docker.Result compose(Duration timeout, String... args) {
        List<String> command = new ArrayList<>(List.of("docker", "compose", "--project-name", PROJECT,
                "--project-directory", composeDir.toString(), "-f", composeDir.resolve("compose.yml").toString(),
                "--env-file", envFile.toString()));
        command.addAll(List.of(args));
        return Docker.run(command, null, timeout);
    }

    /** Runs a command inside a service's container ({@code docker exec -i}). */
    public Docker.Result exec(String service, String stdin, String... command) {
        List<String> full = new ArrayList<>(List.of("docker", "exec", "-i", container(service)));
        full.addAll(List.of(command));
        return Docker.run(full, stdin);
    }

    /** SQL as the PostgreSQL superuser, through the container's local socket; returns unaligned rows. */
    public String sql(String statement) {
        return exec("postgres", statement, "psql", "-X", "-q", "-At", "-v", "ON_ERROR_STOP=1", "-U", "postgres",
                "-d", "apigateway").orFail("psql").text();
    }

    /** SQL as the gateway's own role {@code apigw_gateway}; the password is read inside the container. */
    public Docker.Result sqlAsGateway(String statement) {
        return exec("postgres", statement, "bash", "-c",
                "PGPASSWORD=\"$(cat /run/secrets/GATEWAY_DB_PASSWORD)\" exec psql -X -q -At -v ON_ERROR_STOP=1 "
                        + "-h 127.0.0.1 -U apigw_gateway -d apigateway");
    }

    /** A Redis command, authenticated with the password passed on standard input (never on a command line). */
    public String redis(String... args) {
        List<String> command = new ArrayList<>(List.of("sh", "-c",
                "REDISCLI_AUTH=\"$(cat)\" exec redis-cli --no-auth-warning \"$@\"", "sh"));
        command.addAll(List.of(args));
        return exec("redis", Secrets.read("REDIS_PASSWORD"), command.toArray(String[]::new)).orFail("redis-cli")
                .text();
    }

    /** {@code GET} of a management endpoint inside a gateway or admin container, with its own token. */
    public Docker.Result management(String service, String path, boolean withToken) {
        boolean gateway = service.startsWith("gateway");
        String port = gateway ? "9080" : "9081";
        String tokenFile = gateway ? "GATEWAY_MANAGEMENT_TOKEN" : "ADMIN_MANAGEMENT_TOKEN";
        String auth = withToken
                ? "printf 'Authorization: Bearer %s' \"$(cat /run/secrets/" + tokenFile + ")\" | curl -s -H @- "
                : "curl -s ";
        return exec(service, null, "bash", "-c",
                auth + "-w '\\n%{http_code}' http://127.0.0.1:" + port + path);
    }

    /** Address of a container on one of this project's networks ({@code edge}, {@code backend} or {@code data}). */
    public static String address(String containerName, String network) {
        // A template without quotes: Windows command-line quoting would mangle quoted template strings.
        String all = Docker.run(List.of("docker", "inspect", "-f",
                "{{range $name, $net := .NetworkSettings.Networks}}{{$name}}={{$net.IPAddress}};{{end}}",
                containerName)).orFail("docker inspect networks").text();
        for (String entry : all.split(";")) {
            String[] nameAndIp = entry.split("=", 2);
            if (nameAndIp.length == 2 && nameAndIp[0].equals(PROJECT + "_" + network)) {
                return nameAndIp[1];
            }
        }
        throw new AssertionError(containerName + " is not on network " + network + ": " + all);
    }

    public String health(String service) {
        return Docker.run(List.of("docker", "inspect", "-f", "{{if .State.Health}}{{.State.Health.Status}}"
                + "{{else}}{{.State.Status}}{{end}}", container(service))).text();
    }

    public String inspect(String service, String format) {
        return Docker.run(List.of("docker", "inspect", "-f", format, container(service))).orFail("docker inspect")
                .text();
    }

    public void stop(String service) {
        log("stopping " + service);
        compose(Duration.ofMinutes(2), "stop", "--timeout", "30", service).orFail("compose stop " + service);
    }

    /** Starts a stopped service and waits until its healthcheck passes. */
    public void startAndAwaitHealthy(String service) {
        log("starting " + service);
        compose(Duration.ofMinutes(2), "start", service).orFail("compose start " + service);
        await("healthy: " + service).atMost(Duration.ofMinutes(3)).pollInterval(Duration.ofSeconds(1))
                .until(() -> health(service).equals("healthy"));
    }

    /**
     * A throwaway container on the edge network with curl and bash (the demo-backend image), standing for an outside
     * client with its own address. Removed with the stack.
     */
    public Probe probe(String name) {
        String container = PROJECT + "-probe-" + name;
        Docker.run(List.of("docker", "rm", "-f", container));
        Docker.run(List.of("docker", "run", "-d", "--name", container, "--network", PROJECT + "_edge",
                "--label", "com.docker.compose.project=" + PROJECT, "--read-only", "--cap-drop", "ALL",
                "--security-opt", "no-new-privileges", "--entrypoint", "sleep",
                "apigw/demo-backend:" + IMAGE_TAG, "infinity")).orFail("docker run probe " + name);
        probes.add(container);
        return new Probe(container, address(container, "edge"));
    }

    /** A probe created once per run and shared by the test classes ({@code a}: the usual outside client). */
    public Probe sharedProbe(String name) {
        return sharedProbes.computeIfAbsent(name, this::probe);
    }

    @Override
    public void close() {
        if (Boolean.getBoolean("e2e.keep")) {
            log("-De2e.keep=true: leaving " + PROJECT + " running (remove it with: docker compose -p " + PROJECT
                    + " down -v)");
            return;
        }
        log("removing " + PROJECT + " (containers, volumes, networks, probes, e2e images)");
        removeProbes();
        Docker.Result down = compose(Duration.ofMinutes(3), "down", "-v", "--remove-orphans", "--timeout", "30");
        Docker.run(List.of("docker", "image", "rm", "apigw/gateway-service:" + IMAGE_TAG,
                "apigw/admin-service:" + IMAGE_TAG, "apigw/demo-backend:" + IMAGE_TAG));
        String left = Docker.run(List.of("docker", "ps", "-a", "-q", "--filter",
                "label=com.docker.compose.project=" + PROJECT)).text()
                + Docker.run(List.of("docker", "volume", "ls", "-q", "--filter", "name=" + PROJECT)).text()
                + Docker.run(List.of("docker", "network", "ls", "-q", "--filter", "name=" + PROJECT)).text();
        log(down.ok() && left.isEmpty() ? "removed; no " + PROJECT + " container, volume or network is left"
                : "cleanup incomplete (exit " + down.exitCode() + "), left: " + left);
    }

    private void removeProbes() {
        List<String> names = new ArrayList<>(probes);
        Docker.run(List.of("docker", "ps", "-a", "--format", "{{.Names}}", "--filter",
                "name=" + PROJECT + "-probe-")).text().lines().filter(n -> !n.isBlank()).forEach(names::add);
        for (String name : names) {
            Docker.run(List.of("docker", "rm", "-f", name));
        }
        probes.clear();
    }

    private static void writeEnvFile(Path envFile, Path secrets) {
        String content = String.join("\n",
                "# Generated by the e2e tests: the " + PROJECT + " stack. Holds no secret, only the folder name.",
                "APIGW_SECRETS_DIR=" + secrets.toString().replace('\\', '/'),
                "APIGW_IMAGE_TAG=" + IMAGE_TAG,
                "APIGW_HOST_PORT=" + NGINX_PORT,
                "ADMIN_HOST_PORT=" + ADMIN_PORT,
                "APIGW_EDGE_SUBNET=" + EDGE_NET + ".0/24",
                "APIGW_BACKEND_SUBNET=" + BACKEND_NET + ".0/24",
                "APIGW_DATA_SUBNET=" + DATA_NET + ".0/24",
                "APIGW_DEMO_BACKEND_IP=" + DEMO_BACKEND_IP,
                "APIGW_GATEWAY_1_EDGE_IP=" + GATEWAY_1_IP,
                "APIGW_GATEWAY_2_EDGE_IP=" + GATEWAY_2_IP,
                "APIGW_ADMIN_EDGE_IP=" + ADMIN_IP,
                "APIGW_NGINX_EDGE_IP=" + NGINX_IP, "");
        try {
            Files.createDirectories(envFile.getParent());
            Files.writeString(envFile, content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The jar must exist and be newer than its module's Java sources and resources (run the normal build first). */
    private static void checkJar(Path jar) {
        if (!Files.isRegularFile(jar)) {
            throw new IllegalStateException(jar + " does not exist: build it first (.\\mvnw.cmd -B -ntp -Pe2e verify "
                    + "builds every module)");
        }
        // Only what goes into the jar; files such as src/main/docker/entrypoint.sh go into the image directly.
        Path module = jar.getParent().getParent();
        try (Stream<Path> files = Stream.of(module.resolve("src/main/java"), module.resolve("src/main/resources"))
                .filter(Files::isDirectory).flatMap(ComposeStack::walk)) {
            long jarTime = Files.getLastModifiedTime(jar).toMillis();
            Path newer = files.filter(Files::isRegularFile)
                    .filter(file -> lastModified(file) > jarTime)
                    .findFirst().orElse(null);
            if (newer != null) {
                throw new IllegalStateException(jar.getFileName() + " is older than " + newer
                        + ": rebuild it (.\\mvnw.cmd -B -ntp -Pe2e verify)");
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Stream<Path> walk(Path directory) {
        try {
            return Files.walk(directory);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static long lastModified(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String required(String property) {
        String value = System.getProperty(property);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("system property " + property + " is not set (run through Maven)");
        }
        return value;
    }

    static void log(String message) {
        System.out.println("[e2e] " + message);
    }
}
