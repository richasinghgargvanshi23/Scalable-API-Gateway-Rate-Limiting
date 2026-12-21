package com.richasingh.apigateway.admin.shared.persistence;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/**
 * Named database constraints whose violation is an expected, user-correctable situation
 * (duplicates and references to missing records), with a safe, user-facing message.
 *
 * <p>Constraint names come from the Flyway migrations. CHECK constraints are not listed: the entity
 * validation rules mirror them, so a CHECK violation reaching the database indicates a programming error and
 * is reported generically. Messages never echo submitted values or SQL.
 */
public enum DatabaseConstraint {

    ADMIN_USERNAME_UNIQUE("uk_admin_users_username", "username", "An administrator with this username already exists."),
    CLIENT_NAME_UNIQUE("uk_clients_name_lower", "name", "A client with this name already exists."),
    API_KEY_HASH_UNIQUE("uk_api_keys_key_hash", "key", "The generated API key collides with an existing key; generate a new one."),
    API_KEY_CLIENT_EXISTS("fk_api_keys_client", "clientId", "The referenced client does not exist."),
    BACKEND_SERVICE_NAME_UNIQUE("uk_backend_services_name", "name", "A backend service with this name already exists."),
    BACKEND_SERVICE_ROUTE_ID_UNIQUE("uk_backend_services_route_id", "routeId", "A backend service with this route id already exists."),
    BACKEND_SERVICE_PATH_PREFIX_UNIQUE("uk_backend_services_path_prefix", "pathPrefix", "Another backend service already uses this path prefix."),
    ACCESS_GRANT_UNIQUE("pk_client_service_access", "serviceId", "The client already has access to this service."),
    ACCESS_GRANT_CLIENT_EXISTS("fk_client_service_access_client", "clientId", "The referenced client does not exist."),
    ACCESS_GRANT_SERVICE_EXISTS("fk_client_service_access_service", "serviceId", "The referenced backend service does not exist."),
    RATE_LIMIT_SCOPE_UNIQUE("uk_rate_limit_configs_scope", "scope", "A rate-limit policy already exists for this client and service scope."),
    RATE_LIMIT_CLIENT_EXISTS("fk_rate_limit_configs_client", "clientId", "The referenced client does not exist."),
    RATE_LIMIT_SERVICE_EXISTS("fk_rate_limit_configs_service", "serviceId", "The referenced backend service does not exist.");

    private final String constraintName;
    private final String field;
    private final String message;

    DatabaseConstraint(String constraintName, String field, String message) {
        this.constraintName = constraintName;
        this.field = field;
        this.message = message;
    }

    /** Case-insensitive lookup by the constraint (or unique index) name reported by PostgreSQL. */
    public static Optional<DatabaseConstraint> fromConstraintName(String constraintName) {
        if (constraintName == null) {
            return Optional.empty();
        }
        String normalized = constraintName.toLowerCase(Locale.ROOT);
        return Arrays.stream(values())
                .filter(constraint -> constraint.constraintName.equals(normalized))
                .findFirst();
    }

    public String constraintName() {
        return constraintName;
    }

    /** Name of the API field the violation relates to. */
    public String field() {
        return field;
    }

    /** Safe, user-facing message. */
    public String message() {
        return message;
    }
}
