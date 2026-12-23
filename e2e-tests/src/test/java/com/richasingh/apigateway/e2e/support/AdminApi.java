package com.richasingh.apigateway.e2e.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

/**
 * The admin-service REST API on its published host port, as an administrator. All test data is created through it;
 * tokens and API keys are registered with {@link Secrets} so they are never printed.
 */
public final class AdminApi {

    /** An API key: its id and its one-time plain value. {@code toString} hides the value. */
    public record ApiKey(String id, String value) {
        @Override
        public String toString() {
            return "ApiKey[" + id + "]";
        }
    }

    private final String baseUrl;
    private final String token;

    private AdminApi(String baseUrl, String token) {
        this.baseUrl = baseUrl;
        this.token = token;
    }

    /** Logs in with the bootstrap administrator from the secret files. */
    public static AdminApi asBootstrapAdmin(ComposeStack stack) {
        return as(stack, Secrets.read("BOOTSTRAP_ADMIN_USERNAME"), Secrets.read("BOOTSTRAP_ADMIN_PASSWORD"));
    }

    public static AdminApi as(ComposeStack stack, String username, String password) {
        Http.Response login = login(stack, username, password);
        assertThat(login.status()).as("admin login").isEqualTo(200);
        return new AdminApi(stack.adminUrl(), Secrets.register(login.json("$.accessToken")));
    }

    public static Http.Response login(ComposeStack stack, String username, String password) {
        return Http.send("POST", stack.adminUrl() + "/api/v1/auth/login", Map.of(),
                Json.obj("username", username, "password", password));
    }

    public String token() {
        return token;
    }

    public Http.Response get(String path) {
        return Http.get(baseUrl + path, auth());
    }

    /** GET that must answer 200; returns one value of the JSON body. */
    public <T> T getJson(String path, String jsonPath) {
        Http.Response response = get(path);
        assertThat(response.status()).as("GET %s: %s", path, response).isEqualTo(200);
        return response.json(jsonPath);
    }

    public Http.Response post(String path, String body) {
        return Http.send("POST", baseUrl + path, auth(), body);
    }

    public Http.Response delete(String path) {
        return Http.send("DELETE", baseUrl + path, auth(), null);
    }

    /** Registers a backend service; {@code extra} are further name/value pairs of the create request. */
    public String createService(String name, String routeId, String pathPrefix, Object... extra) {
        Object[] fields = new Object[8 + extra.length];
        System.arraycopy(new Object[] {"name", name, "routeId", routeId, "pathPrefix", pathPrefix, "targetUri",
                "http://" + ComposeStack.DEMO_BACKEND_IP + ":8090"}, 0, fields, 0, 8);
        System.arraycopy(extra, 0, fields, 8, extra.length);
        Object[] withStrip = appendIfMissing(fields, "stripPrefix", 2);
        return created(post("/api/v1/backend-services", Json.obj(withStrip)), "backend service");
    }

    public String createClient(String name) {
        return created(post("/api/v1/clients", Json.obj("name", name, "description", "e2e test client")), "client");
    }

    public ApiKey createKey(String clientId) {
        Http.Response response = post("/api/v1/clients/" + clientId + "/api-keys", Json.obj("name", "e2e key"));
        assertThat(response.status()).as("create API key: %s", response).isEqualTo(201);
        return new ApiKey(response.json("$.id"), Secrets.register(response.json("$.apiKey")));
    }

    public void grant(String clientId, String serviceId) {
        Http.Response response = post("/api/v1/clients/" + clientId + "/access", Json.obj("serviceId", serviceId));
        assertThat(response.status()).as("grant access: %s", response).isIn(200, 201);
    }

    public String createPolicy(String serviceId, int burst, int replenishTokens, int periodSeconds) {
        return created(post("/api/v1/rate-limits", Json.obj("serviceId", serviceId, "burstCapacity", burst,
                "replenishTokens", replenishTokens, "replenishPeriodSeconds", periodSeconds)), "rate-limit policy");
    }

    public void revoke(String clientId, String keyId) {
        Http.Response response = post("/api/v1/clients/" + clientId + "/api-keys/" + keyId + "/revoke", null);
        assertThat(response.status()).as("revoke key: %s", response).isIn(200, 204);
    }

    /** Deletes what a test created; a resource that is already gone (404) is fine. */
    public void deleteQuietly(String path) {
        assertThat(delete(path).status()).as("delete %s", path).isIn(200, 204, 404, 409);
    }

    private static String created(Http.Response response, String what) {
        assertThat(response.status()).as("create %s: %s", what, response).isEqualTo(201);
        return response.json("$.id");
    }

    private Map<String, String> auth() {
        return Map.of("Authorization", "Bearer " + token);
    }

    private static Object[] appendIfMissing(Object[] fields, String name, Object value) {
        for (int i = 0; i < fields.length; i += 2) {
            if (name.equals(fields[i])) {
                return fields;
            }
        }
        Object[] result = java.util.Arrays.copyOf(fields, fields.length + 2);
        result[fields.length] = name;
        result[fields.length + 1] = value;
        return result;
    }
}
