package com.richasingh.apigateway.gateway.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.richasingh.apigateway.common.apikey.ApiKeyGenerator;
import com.richasingh.apigateway.gateway.routing.GatewayIntegrationTestSupport;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/**
 * Phase 11 trusted-proxy handling over real HTTP, with PostgreSQL and Redis: the test client connects from
 * 127.0.0.1, which is configured here as the only trusted proxy, so it stands in for Nginx. The client address that
 * proxy reports in {@code X-Forwarded-For} is then used for the failed-attempt throttle and stored as
 * {@code client_ip}; entries a client wrote itself never win. The opposite (no trusted proxy: the header is ignored)
 * is covered in the shared context by {@code GatewayMultiInstanceIT} and {@code GatewayRequestLogIT}.
 * Requires Docker.
 */
@TestPropertySource(properties = "gateway.client-address.trusted-proxies=127.0.0.1/32")
class GatewayTrustedProxyIT extends GatewayIntegrationTestSupport {

    private static final String CLIENT_A = "203.0.113.50";
    private static final String CLIENT_B = "203.0.113.51";

    private IssuedKey key;

    @BeforeEach
    void routeAndClient() {
        givenRoutes(route("proxied", "/api/proxied", STUB.baseUrl()).strip(2));
        deleteAllPolicies();
        rateLimitsChanged(null, null);
        UUID clientId = insertClient("proxied");
        key = issueKey(clientId);
        grant(clientId, "proxied");
        clearThrottle();
    }

    @AfterEach
    void clearThrottle() {
        for (String address : List.of(CLIENT_A, CLIENT_B, "127.0.0.1")) {
            redis.delete("apigw:auth-fail:" + address).block(Duration.ofSeconds(5));
        }
    }

    @Test
    void theAddressReportedByTheTrustedProxyIsStoredAsClientIp() {
        UUID single = send(key.value(), CLIENT_A, 200);
        UUID spoofed = send(key.value(), "1.1.1.1, " + CLIENT_B, 200);
        UUID withoutHeader = send(key.value(), null, 200);
        UUID notAnAddress = send(key.value(), "client.example", 200);

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            assertThat(clientIp(single)).isEqualTo(CLIENT_A);
            // The client-written 1.1.1.1 is ignored: the proxy-added entry (rightmost untrusted) wins.
            assertThat(clientIp(spoofed)).isEqualTo(CLIENT_B);
            assertThat(clientIp(withoutHeader)).isEqualTo("127.0.0.1");
            assertThat(clientIp(notAnAddress)).isEqualTo("127.0.0.1");
        });
    }

    @Test
    void theThrottleCountsPerReportedClientAddress() {
        String unknownKey = new ApiKeyGenerator().generate().value();
        redis.opsForValue().set("apigw:auth-fail:" + CLIENT_A, "100000", Duration.ofSeconds(60))
                .block(Duration.ofSeconds(5));

        // Client A is throttled; client B, behind the same proxy, is not.
        send(unknownKey, CLIENT_A, 429);
        send(unknownKey, CLIENT_B, 401);
        // The proxy's own address is not throttled for its clients' failures.
        send(unknownKey, null, 401);

        assertThat(failures(CLIENT_B)).isEqualTo(1);
        assertThat(failures("127.0.0.1")).isEqualTo(1);
    }

    @Test
    void aClientCannotEscapeItsThrottleByAddingForwardingEntries() {
        String unknownKey = new ApiKeyGenerator().generate().value();
        redis.opsForValue().set("apigw:auth-fail:" + CLIENT_A, "100000", Duration.ofSeconds(60))
                .block(Duration.ofSeconds(5));

        // Behind an appending proxy, client A puts a fresh address in front of its real one: still throttled.
        send(unknownKey, CLIENT_B + ", " + CLIENT_A, 429);
        assertThat(failures(CLIENT_B)).isZero();
    }

    private UUID send(String apiKey, String forwardedFor, int expectedStatus) {
        UUID requestId = UUID.randomUUID();
        anonymousClient().get().uri("/api/proxied/echo")
                .headers(headers -> {
                    headers.set("X-API-Key", apiKey);
                    headers.set("X-Request-Id", requestId.toString());
                    if (forwardedFor != null) {
                        headers.set("X-Forwarded-For", forwardedFor);
                    }
                })
                .exchange()
                .expectStatus().isEqualTo(expectedStatus);
        return requestId;
    }

    private long failures(String address) {
        String value = redis.opsForValue().get("apigw:auth-fail:" + address).block(Duration.ofSeconds(5));
        return value == null ? 0 : Long.parseLong(value);
    }

    private static String clientIp(UUID requestId) throws Exception {
        try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT host(client_ip) FROM request_logs WHERE request_id = ?")) {
            statement.setObject(1, requestId);
            List<String> values = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    values.add(rows.getString(1));
                }
            }
            assertThat(values).as("rows for request %s", requestId).hasSize(1);
            return values.getFirst();
        }
    }
}
