package com.richasingh.apigateway.demo;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Endpoints for demonstrating and testing gateway routing and failure handling. All responses are JSON.
 *
 * <ul>
 *   <li>{@code /echo/**} (any method): what the backend received: method, path, raw query, headers and body.</li>
 *   <li>{@code /status/{code}}: answers with the given status (200-599).</li>
 *   <li>{@code /delay/{millis}}: answers after the given delay (at most 30 s), to exercise response timeouts.</li>
 *   <li>{@code /fail}: always 500, to exercise backend errors.</li>
 *   <li>{@code /redirect}: a fixed 302 to the cloud metadata address, to show the gateway does not follow it.</li>
 * </ul>
 *
 * <p>Blocking calls are fine here: requests run on virtual threads ({@code spring.threads.virtual.enabled}).
 */
@RestController
public class DemoController {

    static final long MAX_DELAY_MS = 30_000;
    static final int MAX_ECHO_BODY_BYTES = 64 * 1024;

    /** A fixed, well-known blocked destination (never configurable, so this is not an open redirect). */
    static final String REDIRECT_TARGET = "http://169.254.169.254/latest/meta-data/";

    /** Header values the echo never reflects; it reports only that they were present. */
    private static final Set<String> MASKED_HEADERS = Set.of("authorization", "cookie", "proxy-authorization",
            "x-api-key");

    @RequestMapping({"/echo", "/echo/**"})
    public Map<String, Object> echo(HttpServletRequest request, @RequestBody(required = false) byte[] body) {
        if (body != null && body.length > MAX_ECHO_BODY_BYTES) {
            throw new DemoException(HttpStatus.CONTENT_TOO_LARGE, "Echo body is limited to 64 KiB");
        }
        Map<String, Object> headers = new LinkedHashMap<>();
        for (String name : Collections.list(request.getHeaderNames())) {
            String key = name.toLowerCase(Locale.ROOT);
            headers.put(key, MASKED_HEADERS.contains(key) ? "<present>" : String.join(", ",
                    Collections.list(request.getHeaders(name))));
        }
        Map<String, Object> echo = new LinkedHashMap<>();
        echo.put("method", request.getMethod());
        echo.put("path", request.getRequestURI());
        echo.put("query", request.getQueryString());
        echo.put("headers", headers);
        echo.put("body", body == null ? null : new String(body, StandardCharsets.UTF_8));
        return echo;
    }

    @RequestMapping("/status/{code}")
    public ResponseEntity<Map<String, Object>> status(@PathVariable int code) {
        if (code < 200 || code > 599) {
            throw new DemoException(HttpStatus.BAD_REQUEST, "Status must be between 200 and 599");
        }
        return ResponseEntity.status(code).body(Map.of("status", code));
    }

    @GetMapping("/delay/{millis}")
    public Map<String, Object> delay(@PathVariable long millis) throws InterruptedException {
        if (millis < 0 || millis > MAX_DELAY_MS) {
            throw new DemoException(HttpStatus.BAD_REQUEST, "Delay must be between 0 and 30000 ms");
        }
        Thread.sleep(Duration.ofMillis(millis));
        return Map.of("delayedMs", millis);
    }

    @RequestMapping("/fail")
    public ResponseEntity<Map<String, Object>> fail() {
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Map.of("error", "Simulated backend failure"));
    }

    @GetMapping("/redirect")
    public ResponseEntity<Void> redirect() {
        return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, REDIRECT_TARGET).build();
    }
}
