package com.richasingh.apigateway.common.ssrf;

import java.util.Objects;

/**
 * A backend URL was refused by {@link UrlSafetyPolicy}. The message is a fixed text per {@link Reason} and never
 * contains the URL, so it is safe to return to API callers.
 */
public class UnsafeUrlException extends RuntimeException {

    /** Why a URL was refused. */
    public enum Reason {
        INVALID_SYNTAX("must be an absolute URL such as https://orders.internal:8443"),
        SCHEME_NOT_ALLOWED("uses a scheme that is not allowed"),
        USERINFO_NOT_ALLOWED("must not contain user information"),
        QUERY_OR_FRAGMENT_NOT_ALLOWED("must not contain a query or fragment"),
        PATH_NOT_ALLOWED("must not contain a path"),
        PORT_NOT_ALLOWED("uses a port that is not allowed"),
        INVALID_HOST("has an invalid host"),
        BLOCKED_HOST_NAME("points to a blocked host"),
        UNRESOLVABLE_HOST("has a host name that cannot be resolved"),
        BLOCKED_ADDRESS("resolves to a blocked address"),
        PRIVATE_ADDRESS_NOT_ALLOWED("resolves to a private address that is not allowlisted");

        private final String message;

        Reason(String message) {
            this.message = message;
        }

        public String message() {
            return message;
        }
    }

    private final Reason reason;

    public UnsafeUrlException(Reason reason) {
        super(Objects.requireNonNull(reason, "reason must not be null").message());
        this.reason = reason;
    }

    public Reason getReason() {
        return reason;
    }
}
