package com.richasingh.apigateway.admin.support;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Minimal HTTP client for integration tests against the running admin-service (JDK {@link HttpClient},
 * so no extra test dependency is needed).
 */
public final class AdminHttpClient {

    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final JsonMapper json;
    private final String baseUrl;

    public AdminHttpClient(int port, JsonMapper json) {
        this.baseUrl = "http://localhost:" + port;
        this.json = json;
    }

    public HttpResponse<String> login(String username, String password) {
        String body = json.writeValueAsString(Map.of("username", username, "password", password));
        return send(HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/auth/login"))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build());
    }

    /**
     * Sends raw bytes to the login endpoint. With {@code chunked} the body length is not declared, so the JDK
     * client uses {@code Transfer-Encoding: chunked}.
     */
    public HttpResponse<String> postLogin(byte[] body, boolean chunked) {
        return post("/api/v1/auth/login", body, chunked);
    }

    /**
     * Sends raw bytes as a JSON POST to {@code rawPath}, exactly as written: percent-encoded characters are sent
     * to the server without being decoded or re-encoded.
     */
    public HttpResponse<String> post(String rawPath, byte[] body, boolean chunked) {
        HttpRequest.BodyPublisher publisher = chunked
                ? HttpRequest.BodyPublishers.ofInputStream(() -> new java.io.ByteArrayInputStream(body))
                : HttpRequest.BodyPublishers.ofByteArray(body);
        return send(HttpRequest.newBuilder(URI.create(baseUrl + rawPath))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .POST(publisher)
                .build());
    }

    /** A JSON login body as bytes. */
    public byte[] loginBody(String username, String password) {
        return json.writeValueAsBytes(Map.of("username", username, "password", password));
    }

    public HttpResponse<String> get(String path, String bearerToken) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(30))
                .GET();
        if (bearerToken != null) {
            request.header("Authorization", "Bearer " + bearerToken);
        }
        return send(request.build());
    }

    /** JSON request with a bearer token; {@code body} is serialised with Jackson, {@code null} sends no body. */
    public HttpResponse<String> send(String method, String path, String bearerToken, Object body) {
        HttpRequest.BodyPublisher publisher = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body));
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(30))
                .method(method, publisher);
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        if (bearerToken != null) {
            request.header("Authorization", "Bearer " + bearerToken);
        }
        return send(request.build());
    }

    public HttpResponse<String> postJson(String path, String bearerToken, Object body) {
        return send("POST", path, bearerToken, body);
    }

    public HttpResponse<String> putJson(String path, String bearerToken, Object body) {
        return send("PUT", path, bearerToken, body);
    }

    public HttpResponse<String> delete(String path, String bearerToken) {
        return send("DELETE", path, bearerToken, null);
    }

    public JsonNode body(HttpResponse<String> response) {
        return json.readTree(response.body());
    }

    private HttpResponse<String> send(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }
}
