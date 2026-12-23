package com.richasingh.apigateway.e2e.support;

import static org.awaitility.Awaitility.await;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;

/**
 * Test data for one test: a backend service (demo-backend), a client with an API key and an access grant, all with
 * a unique suffix, created through the admin API. {@link #delete} removes the client (with its keys, grants and
 * policies) and the service.
 */
public record Scenario(String suffix, String serviceId, String routeId, String prefix, String clientId,
        AdminApi.ApiKey key) {

    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * Creates the data and waits until both gateways route the new prefix (each answers 200 directly).
     *
     * @param serviceFields further fields of the backend-service create request (name/value pairs)
     */
    public static Scenario create(AdminApi admin, Probe probe, String label, Object... serviceFields) {
        byte[] random = new byte[3];
        RANDOM.nextBytes(random);
        String suffix = label + "-" + HexFormat.of().formatHex(random);
        String routeId = "e2e-" + suffix;
        String prefix = "/api/e2e-" + suffix;
        String serviceId = admin.createService("e2e " + suffix, routeId, prefix, serviceFields);
        String clientId = admin.createClient("e2e client " + suffix);
        AdminApi.ApiKey key = admin.createKey(clientId);
        admin.grant(clientId, serviceId);
        Scenario scenario = new Scenario(suffix, serviceId, routeId, prefix, clientId, key);
        scenario.awaitRoutedByBothGateways(probe, key.value());
        return scenario;
    }

    /** Waits until each gateway, called directly, answers 200 for this route with the given key. */
    public void awaitRoutedByBothGateways(Probe probe, String apiKey) {
        for (int instance = 1; instance <= 2; instance++) {
            String url = "http://" + (instance == 1 ? ComposeStack.GATEWAY_1_IP : ComposeStack.GATEWAY_2_IP)
                    + ":8080" + prefix + "/echo/ready";
            await("gateway-" + instance + " routes " + prefix).atMost(Duration.ofSeconds(60))
                    .pollInterval(Duration.ofMillis(250))
                    .until(() -> probe.status(apiKey, url) == 200);
        }
    }

    public String path(String rest) {
        return prefix + rest;
    }

    public void delete(AdminApi admin) {
        admin.deleteQuietly("/api/v1/clients/" + clientId);
        admin.deleteQuietly("/api/v1/backend-services/" + serviceId);
    }
}
