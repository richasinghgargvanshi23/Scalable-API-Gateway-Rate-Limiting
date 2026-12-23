package com.richasingh.apigateway.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.gateway.routing.GatewayIntegrationTestSupport;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

/**
 * The configured default policy (used when no stored policy matches), in a gateway context of its own where it is
 * enabled with a small burst.
 */
class GatewayDefaultRateLimitIT extends GatewayIntegrationTestSupport {

    /** Dynamic properties take precedence over the shared context's {@code default-policy.enabled=false}. */
    @DynamicPropertySource
    static void enableTheDefaultPolicy(DynamicPropertyRegistry registry) {
        registry.add("gateway.rate-limit.default-policy.enabled", () -> "true");
        registry.add("gateway.rate-limit.default-policy.burst-capacity", () -> "2");
        registry.add("gateway.rate-limit.default-policy.replenish-tokens", () -> "1");
        registry.add("gateway.rate-limit.default-policy.replenish-period-seconds", () -> "3600");
    }

    @BeforeEach
    void routesWithoutPolicies() {
        givenRoutes(route("first", "/api/first", STUB.baseUrl()).strip(2),
                route("second", "/api/second", STUB.baseUrl()).strip(2));
        deleteAllPolicies();
        rateLimitsChanged(null, null);
        deleteRateLimitBuckets();
    }

    private EntityExchangeResult<byte[]> call(String path, int expectedStatus) {
        return client().get().uri(path).exchange().expectStatus().isEqualTo(expectedStatus).expectBody()
                .returnResult();
    }

    @Test
    void withoutAStoredPolicyTheDefaultLimitsEachClientPerService() {
        assertThat(call("/api/first/echo", 200).getResponseHeaders().getFirst("X-RateLimit-Limit")).isEqualTo("2");
        call("/api/first/echo", 200);
        EntityExchangeResult<byte[]> limited = call("/api/first/echo", 429);
        assertThat(limited.getResponseHeaders().getFirst("Retry-After")).isEqualTo("3600");

        // A separate default bucket for the other service.
        call("/api/second/echo", 200);
        call("/api/second/echo", 200);
        call("/api/second/echo", 429);
    }

    @Test
    void aStoredPolicyTakesPrecedenceOverTheDefault() {
        insertPolicy(ROUTING_CLIENT_ID, null, 5, 1, 3_600);
        rateLimitsChanged(ROUTING_CLIENT_ID, null);

        EntityExchangeResult<byte[]> response = call("/api/first/echo", 200);

        assertThat(response.getResponseHeaders().getFirst("X-RateLimit-Limit")).isEqualTo("5");
        assertThat(response.getResponseHeaders().getFirst("X-RateLimit-Remaining")).isEqualTo("4");
        assertThat(redis.keys("apigw:rl:d:*").collectList().block(Duration.ofSeconds(5))).isEmpty();
    }
}
