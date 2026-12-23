package com.richasingh.apigateway.admin.shared.web;

/**
 * The request conflicts with the current state of the resource (HTTP 409): a duplicate, an outdated version, or
 * a state transition that is not allowed (for example revoking a key twice).
 */
public class ConflictException extends RuntimeException {

    public ConflictException(String message) {
        super(message);
    }
}
