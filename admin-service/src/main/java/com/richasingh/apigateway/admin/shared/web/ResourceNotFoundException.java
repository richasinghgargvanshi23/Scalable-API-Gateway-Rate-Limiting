package com.richasingh.apigateway.admin.shared.web;

/**
 * The resource addressed by the request URL does not exist (HTTP 404). Also used when a resource exists but
 * belongs to a different parent (for example an API key of another client), so ownership is never revealed.
 */
public class ResourceNotFoundException extends RuntimeException {

    public ResourceNotFoundException(String resourceName) {
        super(resourceName + " not found");
    }
}
