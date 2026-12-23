package com.richasingh.apigateway.admin.shared.config;

import java.util.Optional;

/**
 * Read access to operating-system environment variables.
 *
 * <p>Used where a value must come <em>only</em> from the process environment, not from Spring properties
 * (which could also be set in configuration files, system properties or command-line arguments). Tests
 * replace the implementation instead of changing the real process environment.
 */
public interface EnvironmentVariables {

    /**
     * @return the variable's value, or empty if it is not set
     */
    Optional<String> get(String name);
}
