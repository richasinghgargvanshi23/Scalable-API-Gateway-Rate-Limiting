package com.richasingh.apigateway.admin.shared.persistence;

import java.util.Arrays;

/**
 * Kind of database integrity violation, derived from the PostgreSQL SQLSTATE code.
 * The API layer maps these to HTTP statuses (for example UNIQUE to 409 Conflict).
 */
public enum ConstraintViolationType {

    UNIQUE("23505"),
    FOREIGN_KEY("23503"),
    CHECK("23514"),
    NOT_NULL("23502"),
    OTHER(null);

    private final String sqlState;

    ConstraintViolationType(String sqlState) {
        this.sqlState = sqlState;
    }

    public static ConstraintViolationType fromSqlState(String sqlState) {
        return Arrays.stream(values())
                .filter(type -> type.sqlState != null && type.sqlState.equals(sqlState))
                .findFirst()
                .orElse(OTHER);
    }
}
