package com.richasingh.apigateway.admin.support;

import com.richasingh.apigateway.admin.shared.persistence.DataIntegrityViolationTranslator;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;

/**
 * Repository integration test against a real PostgreSQL 18 container with the real Flyway schema.
 *
 * <ul>
 *   <li>{@link DataJpaTest}: JPA slice; every test runs in a transaction that is rolled back.</li>
 *   <li>{@code replace = NONE}: never substitute an embedded database; tests must run on PostgreSQL.</li>
 *   <li>Flyway is imported explicitly so the schema always comes from the migrations, and Hibernate's
 *       {@code ddl-auto=validate} checks the entities against it.</li>
 * </ul>
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ImportAutoConfiguration(FlywayAutoConfiguration.class)
@Import({PostgresContainerConfiguration.class, DataIntegrityViolationTranslator.class})
public @interface PostgresDataJpaTest {
}
