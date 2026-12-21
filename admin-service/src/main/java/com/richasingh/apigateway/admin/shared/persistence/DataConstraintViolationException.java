package com.richasingh.apigateway.admin.shared.persistence;

import java.util.Objects;
import java.util.Optional;

/**
 * A database integrity violation translated into application terms.
 *
 * <p>Carries the violation type, the known constraint (if the violated constraint is a recognised
 * user-correctable one) and a message that is safe to return to API callers. The original exception is kept
 * as the cause for server-side logging only.
 */
public class DataConstraintViolationException extends RuntimeException {

    static final String GENERIC_MESSAGE = "The request violates a data integrity rule.";

    private final ConstraintViolationType type;
    private final DatabaseConstraint constraint;
    private final String constraintName;

    public DataConstraintViolationException(ConstraintViolationType type, DatabaseConstraint constraint,
                                            String constraintName, Throwable cause) {
        super(constraint != null ? constraint.message() : GENERIC_MESSAGE, cause);
        this.type = Objects.requireNonNull(type, "type must not be null");
        this.constraint = constraint;
        this.constraintName = constraintName;
    }

    public ConstraintViolationType getType() {
        return type;
    }

    /** The recognised constraint, or empty for unexpected violations. */
    public Optional<DatabaseConstraint> getConstraint() {
        return Optional.ofNullable(constraint);
    }

    /** Raw constraint name reported by the database (for logs), or {@code null} if unknown. */
    public String getConstraintName() {
        return constraintName;
    }
}
