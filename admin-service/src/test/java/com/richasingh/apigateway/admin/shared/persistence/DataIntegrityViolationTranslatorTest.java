package com.richasingh.apigateway.admin.shared.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

class DataIntegrityViolationTranslatorTest {

    private final DataIntegrityViolationTranslator translator = new DataIntegrityViolationTranslator();

    @Test
    void translatesAKnownUniqueViolation() {
        DataIntegrityViolationException exception = springException("23505", "uk_clients_name_lower");

        DataConstraintViolationException translated = translator.translate(exception);

        assertThat(translated.getType()).isEqualTo(ConstraintViolationType.UNIQUE);
        assertThat(translated.getConstraint()).contains(DatabaseConstraint.CLIENT_NAME_UNIQUE);
        assertThat(translated.getConstraint().orElseThrow().field()).isEqualTo("name");
        assertThat(translated.getMessage()).isEqualTo("A client with this name already exists.");
        assertThat(translated.getConstraintName()).isEqualTo("uk_clients_name_lower");
        assertThat(translated.getCause()).isSameAs(exception);
    }

    @Test
    void translatesAKnownForeignKeyViolation() {
        DataConstraintViolationException translated =
                translator.translate(springException("23503", "fk_api_keys_client"));

        assertThat(translated.getType()).isEqualTo(ConstraintViolationType.FOREIGN_KEY);
        assertThat(translated.getConstraint()).contains(DatabaseConstraint.API_KEY_CLIENT_EXISTS);
    }

    @Test
    void reportsAnUnknownConstraintWithAGenericMessage() {
        DataConstraintViolationException translated =
                translator.translate(springException("23514", "ck_backend_services_strip_prefix"));

        assertThat(translated.getType()).isEqualTo(ConstraintViolationType.CHECK);
        assertThat(translated.getConstraint()).isEmpty();
        assertThat(translated.getMessage()).isEqualTo(DataConstraintViolationException.GENERIC_MESSAGE);
        assertThat(translated.getConstraintName()).isEqualTo("ck_backend_services_strip_prefix");
    }

    @Test
    void fallsBackToTheSqlStateWhenHibernateDidNotWrapTheError() {
        DataIntegrityViolationException exception = new DataIntegrityViolationException(
                "insert failed", new SQLException("null value", "23502"));

        DataConstraintViolationException translated = translator.translate(exception);

        assertThat(translated.getType()).isEqualTo(ConstraintViolationType.NOT_NULL);
        assertThat(translated.getConstraint()).isEmpty();
        assertThat(translated.getConstraintName()).isNull();
    }

    @Test
    void handlesAnExceptionWithoutAnyCause() {
        DataConstraintViolationException translated =
                translator.translate(new DataIntegrityViolationException("no cause"));

        assertThat(translated.getType()).isEqualTo(ConstraintViolationType.OTHER);
        assertThat(translated.getConstraint()).isEmpty();
    }

    @Test
    void neverEchoesTheDatabaseErrorTextInTheMessage() {
        DataIntegrityViolationException exception = springException("23505", "uk_admin_users_username");

        DataConstraintViolationException translated = translator.translate(exception);

        assertThat(translated.getMessage()).doesNotContain("Key (", "duplicate key", "secret-value");
    }

    private static DataIntegrityViolationException springException(String sqlState, String constraintName) {
        SQLException sqlException = new SQLException(
                "ERROR: duplicate key value violates constraint; Key (name)=(secret-value) already exists.",
                sqlState);
        ConstraintViolationException hibernateException =
                new ConstraintViolationException("could not execute statement", sqlException, constraintName);
        return new DataIntegrityViolationException("could not execute statement", hibernateException);
    }
}
