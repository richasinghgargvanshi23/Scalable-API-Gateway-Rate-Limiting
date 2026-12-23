package com.richasingh.apigateway.e2e.support;

import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** Reads {@code request_logs} rows that the gateways persisted (buffered, flushed every second). */
public final class RequestLogs {

    /** The stored fields the tests check. */
    public record Row(String gatewayInstance, String outcome, int statusCode, String clientIp, String path,
            String method) {
    }

    private RequestLogs() {
    }

    /** Rows whose path starts with the prefix, oldest first. */
    public static List<Row> withPathPrefix(ComposeStack stack, String pathPrefix) {
        String sql = "SELECT gateway_instance, outcome, status_code, coalesce(host(client_ip), ''), path, method "
                + "FROM request_logs WHERE path LIKE '" + pathPrefix.replace("'", "''") + "%' ORDER BY id";
        return stack.sql(sql).lines().filter(line -> !line.isBlank()).map(line -> {
            String[] f = line.split("\\|", -1);
            return new Row(f[0], f[1], Integer.parseInt(f[2]), f[3], f[4], f[5]);
        }).toList();
    }

    /** Waits until at least {@code count} rows with the prefix match the filter, and returns those rows. */
    public static List<Row> awaitRows(ComposeStack stack, String pathPrefix, java.util.function.Predicate<Row> filter,
            int count) {
        AtomicReference<List<Row>> rows = new AtomicReference<>(List.of());
        await("request_logs rows for " + pathPrefix).atMost(Duration.ofSeconds(30))
                .pollInterval(Duration.ofMillis(300))
                .until(() -> {
                    rows.set(withPathPrefix(stack, pathPrefix).stream().filter(filter).toList());
                    return rows.get().size() >= count;
                });
        return rows.get();
    }

    /** Waits until at least {@code count} rows with the prefix are stored, and returns them. */
    public static List<Row> awaitRows(ComposeStack stack, String pathPrefix, int count) {
        AtomicReference<List<Row>> rows = new AtomicReference<>(List.of());
        await("request_logs rows for " + pathPrefix).atMost(Duration.ofSeconds(30))
                .pollInterval(Duration.ofMillis(300))
                .until(() -> {
                    rows.set(withPathPrefix(stack, pathPrefix));
                    return rows.get().size() >= count;
                });
        return rows.get();
    }
}
