package com.richasingh.apigateway.gateway.routing;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.databind.json.JsonMapper;

/**
 * A small HTTP backend for gateway integration tests, on the JDK's built-in server (no extra dependency), bound to
 * {@code 127.0.0.1} on a free port. Every request is counted by its first path segment.
 *
 * <ul>
 *   <li>{@code /echo/**}: JSON with the method, raw path, raw query, headers and body it received.</li>
 *   <li>{@code /slow}: answers after {@link #SLOW_MS}.</li>
 *   <li>{@code /status/{code}}: answers with that status.</li>
 *   <li>{@code /flaky}: 503 on the first call after {@link #reset()}, then 200.</li>
 *   <li>{@code /redirect}: 302 to the configured location.</li>
 *   <li>{@code /close}: 200 with {@code Connection: close}, forcing a new connection (and DNS lookup) next time.</li>
 * </ul>
 */
public final class StubBackend implements AutoCloseable {

    public static final long SLOW_MS = 3_000;

    /** Longest time a {@code /hold} request waits for {@link #releaseHeld()} before answering anyway. */
    public static final long MAX_HOLD_MS = 10_000;

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpServer server;
    private final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();
    private final AtomicInteger flakyCalls = new AtomicInteger();
    private final AtomicInteger held = new AtomicInteger();
    private volatile CountDownLatch holdLatch = new CountDownLatch(0);
    private volatile String redirectLocation = "http://169.254.169.254/latest/meta-data/";

    StubBackend() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handle);
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + port();
    }

    public void redirectTo(String location) {
        redirectLocation = location;
    }

    public int hits(String firstSegment) {
        AtomicInteger count = hits.get(firstSegment);
        return count == null ? 0 : count.get();
    }

    public int totalHits() {
        return hits.values().stream().mapToInt(AtomicInteger::get).sum();
    }

    public void reset() {
        releaseHeld();
        hits.clear();
        flakyCalls.set(0);
    }

    /**
     * From now on, {@code /hold} requests block until {@link #releaseHeld()} (at most {@link #MAX_HOLD_MS}), so a
     * test can keep a known number of requests in flight.
     */
    public void startHolding() {
        holdLatch = new CountDownLatch(1);
    }

    /** Lets every blocked {@code /hold} request answer {@code 200}; later ones answer at once. */
    public void releaseHeld() {
        holdLatch.countDown();
    }

    /** Number of {@code /hold} requests currently blocked in this backend. */
    public int held() {
        return held.get();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getRawPath();
            String[] segments = path.split("/");
            String first = segments.length > 1 ? segments[1] : "";
            hits.computeIfAbsent(first, key -> new AtomicInteger()).incrementAndGet();
            byte[] body;
            try (InputStream in = exchange.getRequestBody()) {
                body = in.readAllBytes();
            }
            switch (first) {
                case "echo" -> respond(exchange, 200, echo(exchange, path, body));
                case "slow" -> {
                    sleep(SLOW_MS);
                    respond(exchange, 200, Map.of("slow", true));
                }
                case "hold" -> {
                    held.incrementAndGet();
                    try {
                        holdLatch.await(MAX_HOLD_MS, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    } finally {
                        held.decrementAndGet();
                    }
                    respond(exchange, 200, Map.of("held", true));
                }
                case "status" -> respond(exchange, Integer.parseInt(segments[2]), Map.of("status", segments[2]));
                case "flaky" -> respond(exchange, flakyCalls.incrementAndGet() == 1 ? 503 : 200,
                        Map.of("flaky", true));
                case "redirect" -> {
                    exchange.getResponseHeaders().set("Location", redirectLocation);
                    exchange.sendResponseHeaders(302, -1);
                }
                case "own-ratelimit-headers" -> {
                    exchange.getResponseHeaders().set("X-RateLimit-Limit", "999999");
                    exchange.getResponseHeaders().set("X-RateLimit-Remaining", "999999");
                    respond(exchange, 200, Map.of("ownHeaders", true));
                }
                case "close" -> {
                    exchange.getResponseHeaders().set("Connection", "close");
                    respond(exchange, 200, Map.of("closed", true));
                }
                default -> respond(exchange, 404, Map.of("error", "stub has no such path"));
            }
        }
    }

    private static Map<String, Object> echo(HttpExchange exchange, String path, byte[] body) {
        Map<String, Object> headers = new LinkedHashMap<>();
        exchange.getRequestHeaders().forEach((name, values) ->
                headers.put(name.toLowerCase(Locale.ROOT), String.join(", ", values)));
        Map<String, Object> echo = new LinkedHashMap<>();
        echo.put("method", exchange.getRequestMethod());
        echo.put("path", path);
        echo.put("query", exchange.getRequestURI().getRawQuery());
        echo.put("headers", headers);
        echo.put("body", body.length == 0 ? null : new String(body, StandardCharsets.UTF_8));
        return echo;
    }

    private static void respond(HttpExchange exchange, int status, Object payload) throws IOException {
        byte[] json = JSON.writeValueAsBytes(payload);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        if ("HEAD".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        exchange.sendResponseHeaders(status, json.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(json);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }

}
