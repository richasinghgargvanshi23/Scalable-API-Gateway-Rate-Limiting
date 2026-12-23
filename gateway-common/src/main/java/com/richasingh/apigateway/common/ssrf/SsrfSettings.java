package com.richasingh.apigateway.common.ssrf;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Configuration of {@link UrlSafetyPolicy}.
 *
 * @param allowHttp    whether plain {@code http} targets are allowed ({@code https} always is)
 * @param allowedPorts ports a target may use; a URL without a port uses 443 ({@code https}) or 80 ({@code http})
 * @param allowedCidrs private ranges that are explicitly allowed (for example the Compose backend network). They
 *                     never override the absolute blocklist (loopback, link-local, metadata, ...).
 * @param allowLoopback <b>development and tests only</b>: allow loopback targets ({@code 127.0.0.0/8}, {@code ::1}
 *                     and the names {@code localhost} / {@code *.localhost}) so that a gateway and a backend on the
 *                     same machine can be tried out. Every other entry of the absolute blocklist (unspecified,
 *                     link-local, cloud metadata, multicast, reserved) stays blocked. Default {@code false}.
 */
public record SsrfSettings(boolean allowHttp, Set<Integer> allowedPorts, List<CidrBlock> allowedCidrs,
                           boolean allowLoopback) {

    /** Settings with loopback targets blocked (the safe default). */
    public SsrfSettings(boolean allowHttp, Set<Integer> allowedPorts, List<CidrBlock> allowedCidrs) {
        this(allowHttp, allowedPorts, allowedCidrs, false);
    }

    public SsrfSettings {
        allowedPorts = Set.copyOf(Objects.requireNonNull(allowedPorts, "allowedPorts must not be null"));
        allowedCidrs = List.copyOf(Objects.requireNonNull(allowedCidrs, "allowedCidrs must not be null"));
        if (allowedPorts.isEmpty()) {
            throw new IllegalArgumentException("At least one allowed port is required");
        }
        for (int port : allowedPorts) {
            if (port < 1 || port > 65_535) {
                throw new IllegalArgumentException("Allowed port out of range: " + port);
            }
        }
    }
}
