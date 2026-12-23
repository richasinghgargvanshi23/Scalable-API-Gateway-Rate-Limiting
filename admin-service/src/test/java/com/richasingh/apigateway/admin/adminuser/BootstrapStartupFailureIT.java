package com.richasingh.apigateway.admin.adminuser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.richasingh.apigateway.admin.AdminServiceApplication;
import com.richasingh.apigateway.admin.shared.config.EnvironmentVariables;
import com.richasingh.apigateway.admin.support.ContainerImages;
import com.richasingh.apigateway.admin.support.TestSecrets;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Real application startup against an empty PostgreSQL 18.7 database: missing or invalid bootstrap credentials
 * must stop the service, and never appear in the output.
 *
 * <p>The application is started with {@link SpringApplicationBuilder} (not {@code @SpringBootTest}) so the
 * startup failure itself can be asserted. Test classes are excluded from its component scan, so only
 * production beans plus the fake environment below take part.
 */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class BootstrapStartupFailureIT {

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(ContainerImages.POSTGRES);

    /** Fake operating-system environment for the application under test. */
    private static final Map<String, String> ENVIRONMENT = new ConcurrentHashMap<>();

    @AfterEach
    void clearEnvironment() {
        ENVIRONMENT.clear();
    }

    @Test
    void emptyTableWithoutBootstrapVariablesStopsStartup() throws SQLException {
        // SpringApplication.run rethrows the initializer's exception as it is (not wrapped).
        assertThatThrownBy(BootstrapStartupFailureIT::startApplication)
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No administrator exists")
                .hasMessageContaining(BootstrapAdminInitializer.USERNAME_VARIABLE + " and "
                        + BootstrapAdminInitializer.PASSWORD_VARIABLE);

        assertThat(adminCount()).isZero();
    }

    @Test
    void invalidBootstrapPasswordStopsStartupWithoutRevealingTheCredentials(CapturedOutput output) throws SQLException {
        String username = TestSecrets.username("boot");
        String shortPassword = TestSecrets.password().substring(0, 11);
        ENVIRONMENT.put(BootstrapAdminInitializer.USERNAME_VARIABLE, username);
        ENVIRONMENT.put(BootstrapAdminInitializer.PASSWORD_VARIABLE, shortPassword);

        // SpringApplication.run rethrows the initializer's exception as it is (not wrapped).
        assertThatThrownBy(BootstrapStartupFailureIT::startApplication)
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessage(BootstrapAdminInitializer.PASSWORD_VARIABLE + " must be at least 12 characters long");

        assertThat(output.getAll())
                .contains(BootstrapAdminInitializer.PASSWORD_VARIABLE + " must be at least 12 characters long")
                .doesNotContain(shortPassword)
                .doesNotContain(username);
        assertThat(adminCount()).isZero();
    }

    private static ConfigurableApplicationContext startApplication() {
        return new SpringApplicationBuilder(AdminServiceApplication.class, FakeEnvironmentConfiguration.class)
                .initializers(context -> context.getBeanFactory()
                        .registerSingleton("excludeTestClasses", new ExcludeTestClassesFilter()))
                .registerShutdownHook(false)
                .run("--server.port=0",
                        "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                        "--spring.datasource.username=" + POSTGRES.getUsername(),
                        "--spring.datasource.password=" + POSTGRES.getPassword(),
                        "--admin.security.jwt.secret=" + TestSecrets.jwtSecret(),
                        "--admin.api-keys.pepper=" + TestSecrets.apiKeyPepper(),
                        "--admin.management.token=" + TestSecrets.managementToken(),
                        "--management.server.port=0",
                        "--admin.security.password-hash.bcrypt-strength=4");
    }

    private static long adminCount() throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                ResultSet result = connection.createStatement().executeQuery("SELECT count(*) FROM admin_users")) {
            result.next();
            return result.getLong(1);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FakeEnvironmentConfiguration {

        @Bean
        @Primary
        EnvironmentVariables fakeEnvironmentVariables() {
            return name -> Optional.ofNullable(ENVIRONMENT.get(name));
        }
    }

    /** Keeps every class compiled from src/test out of the application's component scan. */
    static class ExcludeTestClassesFilter extends TypeExcludeFilter {

        @Override
        public boolean match(MetadataReader metadataReader, MetadataReaderFactory metadataReaderFactory)
                throws IOException {
            return metadataReader.getResource().getURI().toString().contains("/test-classes/");
        }

        @Override
        public boolean equals(Object other) {
            return other != null && getClass() == other.getClass();
        }

        @Override
        public int hashCode() {
            return getClass().hashCode();
        }
    }
}
