package com.richasingh.apigateway.admin;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Entry point of the admin service (control plane).
 *
 * <p>Runs on Spring MVC with request handling on Java 21 virtual threads and owns the database schema.
 */
@SpringBootApplication
public class AdminServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(AdminServiceApplication.class, args);
    }
}
