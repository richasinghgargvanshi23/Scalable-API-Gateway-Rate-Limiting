package com.richasingh.apigateway.admin.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Access to the OpenAPI document ({@code /v3/api-docs}) and Swagger UI ({@code /swagger-ui.html}).
 *
 * @param publicAccess {@code false} (default): both need a valid admin token like every other endpoint.
 *                     {@code true}: both are public, for local development only (set {@code ADMIN_API_DOCS_PUBLIC}).
 *                     The API itself stays protected either way.
 */
@ConfigurationProperties("admin.api-docs")
public record ApiDocsProperties(@DefaultValue("false") boolean publicAccess) {
}
