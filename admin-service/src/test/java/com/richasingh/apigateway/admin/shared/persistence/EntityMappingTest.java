package com.richasingh.apigateway.admin.shared.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.richasingh.apigateway.admin.access.ClientServiceAccess;
import com.richasingh.apigateway.admin.adminuser.AdminUser;
import com.richasingh.apigateway.admin.apikey.ApiKey;
import com.richasingh.apigateway.admin.backendservice.BackendService;
import com.richasingh.apigateway.admin.client.Client;
import com.richasingh.apigateway.admin.ratelimit.RateLimitConfig;
import com.richasingh.apigateway.admin.requestlog.RequestLog;
import java.util.List;
import org.hibernate.boot.Metadata;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistry;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.hibernate.boot.spi.MetadataImplementor;
import org.hibernate.mapping.PersistentClass;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Builds the Hibernate metamodel for all entities without a database. This catches mapping mistakes
 * (wrong annotations, broken {@code @MapsId}, bad associations) in a fast unit test. Validation of the
 * mappings against the real migrated schema ({@code ddl-auto=validate}) is done by the Testcontainers ITs.
 */
class EntityMappingTest {

    private static final List<Class<?>> ENTITIES = List.of(
            AdminUser.class, Client.class, ApiKey.class, BackendService.class,
            ClientServiceAccess.class, RateLimitConfig.class, RequestLog.class);

    private StandardServiceRegistry registry;

    @BeforeEach
    void createRegistry() {
        registry = new StandardServiceRegistryBuilder()
                .applySetting("hibernate.dialect", "org.hibernate.dialect.PostgreSQLDialect")
                .applySetting("hibernate.boot.allow_jdbc_metadata_access", "false")
                .build();
    }

    @AfterEach
    void destroyRegistry() {
        StandardServiceRegistryBuilder.destroy(registry);
    }

    @Test
    void allEntitiesBuildAValidMetamodel() {
        MetadataSources sources = new MetadataSources(registry);
        ENTITIES.forEach(sources::addAnnotatedClass);

        Metadata metadata = sources.buildMetadata();

        assertThatCode(((MetadataImplementor) metadata)::validate).doesNotThrowAnyException();
        assertThat(metadata.getEntityBindings())
                .extracting(PersistentClass::getMappedClass)
                .containsExactlyInAnyOrderElementsOf(ENTITIES);
    }

    @Test
    void entitiesMapToTheMigratedTables() {
        MetadataSources sources = new MetadataSources(registry);
        ENTITIES.forEach(sources::addAnnotatedClass);

        Metadata metadata = sources.buildMetadata();

        assertThat(metadata.getEntityBindings())
                .extracting(binding -> binding.getTable().getName())
                .containsExactlyInAnyOrder("admin_users", "clients", "api_keys", "backend_services",
                        "client_service_access", "rate_limit_configs", "request_logs");
    }
}
