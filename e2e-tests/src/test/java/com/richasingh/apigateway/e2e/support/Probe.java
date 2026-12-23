package com.richasingh.apigateway.e2e.support;

import java.util.ArrayList;
import java.util.List;

/**
 * A client container on the edge network ({@link ComposeStack#probe}). Requests are made with curl inside it, so
 * they come from its own address. An API key is passed to curl on standard input ({@code -H @-}), so it appears in
 * no command line, neither on the host nor in the container.
 */
public record Probe(String container, String ip) {

    /** HTTP status of a GET, with an optional API key and extra request headers ({@code "Name: value"}). */
    public int status(String apiKey, String url, String... headers) {
        Docker.Result result = curl(apiKey, url, List.of("-o", "/dev/null", "-w", "%{http_code}"), headers);
        return Integer.parseInt(result.orFail("curl " + url).text());
    }

    /** Response headers and body of a GET (headers first, as {@code curl -i} prints them). */
    public String get(String apiKey, String url, String... headers) {
        return curl(apiKey, url, List.of("-i"), headers).orFail("curl " + url).output();
    }

    /** Whether a TCP connection to the address can be opened from this container (3 s limit). */
    public boolean connects(String host, int port) {
        return Docker.run(List.of("docker", "exec", container, "bash", "-c",
                "timeout 3 bash -c 'exec 3<>/dev/tcp/" + host + "/" + port + "'")).ok();
    }

    private Docker.Result curl(String apiKey, String url, List<String> options, String... headers) {
        List<String> command = new ArrayList<>(List.of("docker", "exec", "-i", container, "curl", "-s", "-S",
                "--max-time", "20"));
        command.addAll(options);
        for (String header : headers) {
            command.add("-H");
            command.add(header);
        }
        String stdin = null;
        if (apiKey != null) {
            command.add("-H");
            command.add("@-");
            stdin = "X-API-Key: " + apiKey + "\n";
        }
        command.add(url);
        return Docker.run(command, stdin);
    }
}
