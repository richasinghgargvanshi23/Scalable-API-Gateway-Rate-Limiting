package com.richasingh.apigateway.admin.adminuser;

/**
 * Administrative roles. Stored as text in {@code admin_users.role}.
 */
public enum AdminRole {

    /** Full read/write access to the admin API. */
    ADMIN,

    /** Read-only access to the admin API. */
    VIEWER
}
