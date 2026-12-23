package com.richasingh.apigateway.admin.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * OpenAPI 3 description of the admin API (springdoc). It declares bearer-JWT authentication for every operation, so
 * Swagger UI shows an "Authorize" button; the login endpoint works without a token regardless.
 */
@Configuration(proxyBeanMethods = false)
public class OpenApiConfiguration {

    static final String BEARER_SCHEME = "bearer-jwt";

    @Bean
    OpenAPI adminOpenApi() {
        return new OpenAPI()
                .info(new Info()
                        .title("API Gateway Admin API")
                        .version("v1")
                        .description("Control plane of the Scalable API Gateway: clients, API keys, backend services, "
                                + "access grants and rate limits. Obtain a token from POST /api/v1/auth/login. "
                                + "GET operations need role ADMIN or VIEWER; all other operations need ADMIN."))
                .components(new Components().addSecuritySchemes(BEARER_SCHEME, new SecurityScheme()
                        .type(SecurityScheme.Type.HTTP)
                        .scheme("bearer")
                        .bearerFormat("JWT")))
                .addSecurityItem(new SecurityRequirement().addList(BEARER_SCHEME));
    }
}
