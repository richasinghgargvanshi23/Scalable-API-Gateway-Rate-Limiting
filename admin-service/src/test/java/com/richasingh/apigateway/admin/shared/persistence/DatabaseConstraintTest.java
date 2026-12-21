package com.richasingh.apigateway.admin.shared.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

class DatabaseConstraintTest {

    @Test
    void lookupIsCaseInsensitiveAndNullSafe() {
        assertThat(DatabaseConstraint.fromConstraintName("UK_CLIENTS_NAME_LOWER"))
                .contains(DatabaseConstraint.CLIENT_NAME_UNIQUE);
        assertThat(DatabaseConstraint.fromConstraintName(null)).isEmpty();
        assertThat(DatabaseConstraint.fromConstraintName("no_such_constraint")).isEmpty();
    }

    @Test
    void sqlStatesMapToViolationTypes() {
        assertThat(ConstraintViolationType.fromSqlState("23505")).isEqualTo(ConstraintViolationType.UNIQUE);
        assertThat(ConstraintViolationType.fromSqlState("23503")).isEqualTo(ConstraintViolationType.FOREIGN_KEY);
        assertThat(ConstraintViolationType.fromSqlState("23514")).isEqualTo(ConstraintViolationType.CHECK);
        assertThat(ConstraintViolationType.fromSqlState("23502")).isEqualTo(ConstraintViolationType.NOT_NULL);
        assertThat(ConstraintViolationType.fromSqlState("40001")).isEqualTo(ConstraintViolationType.OTHER);
        assertThat(ConstraintViolationType.fromSqlState(null)).isEqualTo(ConstraintViolationType.OTHER);
    }

    /** Guards against a renamed constraint in a migration silently breaking the error messages. */
    @ParameterizedTest
    @EnumSource(DatabaseConstraint.class)
    void everyMappedConstraintIsDefinedInAMigration(DatabaseConstraint constraint) throws IOException {
        assertThat(allMigrationSql()).contains(constraint.constraintName());
    }

    private static String allMigrationSql() throws IOException {
        Resource[] migrations = new PathMatchingResourcePatternResolver()
                .getResources("classpath:db/migration/V*.sql");
        assertThat(migrations).isNotEmpty();
        StringBuilder sql = new StringBuilder();
        for (Resource migration : migrations) {
            try (InputStream in = migration.getInputStream()) {
                sql.append(new String(in.readAllBytes(), StandardCharsets.UTF_8)).append('\n');
            }
        }
        return sql.toString();
    }

    @Test
    void constraintNamesAreUnique() {
        assertThat(Arrays.stream(DatabaseConstraint.values()).map(DatabaseConstraint::constraintName))
                .doesNotHaveDuplicates()
                .allMatch(Objects::nonNull);
    }
}
