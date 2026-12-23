package com.richasingh.apigateway.admin.shared.web;

import java.util.Objects;
import org.springframework.http.HttpStatus;

/**
 * A request field is invalid for a reason that Bean Validation cannot express. The message is fixed text and never
 * contains the submitted value.
 *
 * <ul>
 *   <li>{@link #invalid}: the value itself is not acceptable (HTTP 400), for example an unsafe backend URL.</li>
 *   <li>{@link #unknownReference}: the value refers to a resource that does not exist (HTTP 422), for example the
 *       {@code serviceId} of a grant. A missing resource in the URL is a 404 instead.</li>
 * </ul>
 */
public class FieldErrorException extends RuntimeException {

    private final HttpStatus status;
    private final String field;

    private FieldErrorException(HttpStatus status, String field, String message) {
        super(message);
        this.status = status;
        this.field = Objects.requireNonNull(field, "field must not be null");
    }

    public static FieldErrorException invalid(String field, String message) {
        return new FieldErrorException(HttpStatus.BAD_REQUEST, field, message);
    }

    public static FieldErrorException unknownReference(String field, String resourceName) {
        return new FieldErrorException(HttpStatus.UNPROCESSABLE_CONTENT, field,
                "The referenced " + resourceName + " does not exist.");
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getField() {
        return field;
    }
}
