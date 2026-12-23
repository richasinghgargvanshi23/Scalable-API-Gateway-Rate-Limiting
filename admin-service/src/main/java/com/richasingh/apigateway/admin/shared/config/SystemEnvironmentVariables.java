package com.richasingh.apigateway.admin.shared.config;

import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * {@link EnvironmentVariables} backed by {@link System#getenv(String)}.
 */
@Component
public class SystemEnvironmentVariables implements EnvironmentVariables {

    @Override
    public Optional<String> get(String name) {
        return Optional.ofNullable(System.getenv(name));
    }
}
