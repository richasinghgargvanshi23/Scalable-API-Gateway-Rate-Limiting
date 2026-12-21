package com.richasingh.apigateway.admin.shared.persistence;

import java.sql.SQLException;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

/**
 * Translates Spring's {@link DataIntegrityViolationException} into a {@link DataConstraintViolationException}
 * that names the violated constraint and carries a safe message.
 *
 * <p>Why a translator instead of checking for duplicates before every insert: a "check then insert" is a
 * race (two concurrent requests can both pass the check). The database constraint is the only reliable
 * guard, so the application lets the insert fail and turns the failure into a meaningful error.
 *
 * <p>The constraint name is taken from Hibernate's {@link ConstraintViolationException}, which extracts it
 * from the PostgreSQL error; the violation type comes from the SQLSTATE code.
 */
@Component
public class DataIntegrityViolationTranslator {

    public DataConstraintViolationException translate(DataIntegrityViolationException exception) {
        String constraintName = null;
        String sqlState = null;

        for (Throwable cause = exception; cause != null; cause = nextCause(cause)) {
            if (cause instanceof ConstraintViolationException hibernateViolation) {
                constraintName = hibernateViolation.getConstraintName();
                sqlState = hibernateViolation.getSQLState();
                break;
            }
            if (cause instanceof SQLException sqlException && sqlState == null) {
                sqlState = sqlException.getSQLState();
            }
        }

        ConstraintViolationType type = ConstraintViolationType.fromSqlState(sqlState);
        DatabaseConstraint constraint = DatabaseConstraint.fromConstraintName(constraintName).orElse(null);
        return new DataConstraintViolationException(type, constraint, constraintName, exception);
    }

    private static Throwable nextCause(Throwable throwable) {
        Throwable cause = throwable.getCause();
        return cause == throwable ? null : cause;
    }
}
