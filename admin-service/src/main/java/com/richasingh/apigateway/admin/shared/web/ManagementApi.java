package com.richasingh.apigateway.admin.shared.web;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a management REST controller. {@link ManagementExceptionHandler} applies only to controllers with this
 * annotation, so the login endpoint keeps its own, separately tested error handling.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface ManagementApi {
}
