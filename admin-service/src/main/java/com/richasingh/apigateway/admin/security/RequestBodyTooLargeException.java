package com.richasingh.apigateway.admin.security;

import java.io.IOException;

/**
 * Thrown while reading a request body that grows past its limit (used for bodies sent without a
 * {@code Content-Length}, for example with chunked transfer encoding).
 */
public class RequestBodyTooLargeException extends IOException {

    public RequestBodyTooLargeException(long maxBytes) {
        super("Request body exceeds " + maxBytes + " bytes");
    }
}
