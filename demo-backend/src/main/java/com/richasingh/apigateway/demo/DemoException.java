package com.richasingh.apigateway.demo;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** A client error of a demo endpoint, rendered by Spring as Problem Details with a fixed message. */
class DemoException extends ResponseStatusException {

    DemoException(HttpStatus status, String reason) {
        super(status, reason);
    }
}
