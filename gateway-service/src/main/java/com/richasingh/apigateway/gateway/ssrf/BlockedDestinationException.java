package com.richasingh.apigateway.gateway.ssrf;

import com.richasingh.apigateway.common.ssrf.UnsafeUrlException.Reason;
import java.util.Objects;

/**
 * The gateway refused to open a connection because the destination, as resolved at connection time, is not allowed
 * by the SSRF policy. The message names only the reason, never the host or address, so it cannot leak backend
 * details even if it ends up somewhere visible. It is deliberately not an {@link java.io.IOException}, so the retry
 * filter (which retries connection errors) never retries it.
 */
public class BlockedDestinationException extends RuntimeException {

    private final Reason reason;

    public BlockedDestinationException(Reason reason) {
        super("Destination refused by the SSRF policy: " + Objects.requireNonNull(reason, "reason").name(), null,
                false, false);
        this.reason = reason;
    }

    public Reason getReason() {
        return reason;
    }
}
