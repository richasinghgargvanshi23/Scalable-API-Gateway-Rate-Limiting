package com.richasingh.apigateway.admin.support;

import org.testcontainers.utility.DockerImageName;

/**
 * Container image versions used by integration tests; they match {@code docs/compatibility.md}.
 */
public final class ContainerImages {

    public static final DockerImageName POSTGRES = DockerImageName.parse("postgres:18.7");
    public static final DockerImageName REDIS = DockerImageName.parse("redis:8.10.5");
    public static final int REDIS_PORT = 6379;

    private ContainerImages() {
    }
}
