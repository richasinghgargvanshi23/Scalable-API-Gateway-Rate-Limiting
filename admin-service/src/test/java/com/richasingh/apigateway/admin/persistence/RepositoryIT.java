package com.richasingh.apigateway.admin.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.richasingh.apigateway.admin.access.ClientServiceAccess;
import com.richasingh.apigateway.admin.access.ClientServiceAccessRepository;
import com.richasingh.apigateway.admin.adminuser.AdminRole;
import com.richasingh.apigateway.admin.adminuser.AdminUser;
import com.richasingh.apigateway.admin.adminuser.AdminUserRepository;
import com.richasingh.apigateway.admin.apikey.ApiKey;
import com.richasingh.apigateway.admin.apikey.ApiKeyRepository;
import com.richasingh.apigateway.admin.backendservice.BackendService;
import com.richasingh.apigateway.admin.backendservice.BackendServiceRepository;
import com.richasingh.apigateway.admin.client.Client;
import com.richasingh.apigateway.admin.client.ClientRepository;
import com.richasingh.apigateway.admin.ratelimit.RateLimitConfig;
import com.richasingh.apigateway.admin.ratelimit.RateLimitConfigRepository;
import com.richasingh.apigateway.admin.requestlog.RequestLogRepository;
import com.richasingh.apigateway.admin.shared.persistence.ConstraintViolationType;
import com.richasingh.apigateway.admin.shared.persistence.DataConstraintViolationException;
import com.richasingh.apigateway.admin.shared.persistence.DataIntegrityViolationTranslator;
import com.richasingh.apigateway.admin.shared.persistence.DatabaseConstraint;
import com.richasingh.apigateway.admin.support.PostgresDataJpaTest;
import com.richasingh.apigateway.common.model.ApiKeyStatus;
import com.richasingh.apigateway.common.model.RequestOutcome;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jpa.test.autoconfigure.TestEntityManager;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Repositories and entities against the real Flyway-migrated PostgreSQL 18 schema. Each test runs in its own
 * rolled-back transaction. Requires Docker.
 */
@PostgresDataJpaTest
class RepositoryIT {

    private static final String HASH = "0123456789abcdef".repeat(4);

    @Autowired private TestEntityManager entityManager;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private AdminUserRepository adminUsers;
    @Autowired private ClientRepository clients;
    @Autowired private ApiKeyRepository apiKeys;
    @Autowired private BackendServiceRepository services;
    @Autowired private ClientServiceAccessRepository accessGrants;
    @Autowired private RateLimitConfigRepository rateLimits;
    @Autowired private RequestLogRepository requestLogs;
    @Autowired private DataIntegrityViolationTranslator translator;

    private Client savedClient(String name) {
        return clients.saveAndFlush(new Client(name, null, null, null));
    }

    private BackendService savedService(String routeId) {
        return services.saveAndFlush(new BackendService(
                "Service " + routeId, routeId, "/api/" + routeId, "http://" + routeId + ":8080"));
    }

    @Test
    void adminUserRoundTripsAndIsFoundByNormalizedUsername() {
        adminUsers.saveAndFlush(new AdminUser("Richa", "$2a$12$hash", AdminRole.ADMIN));
        entityManager.clear();

        AdminUser loaded = adminUsers.findByUsername("richa").orElseThrow();
        assertThat(loaded.getRole()).isEqualTo(AdminRole.ADMIN);
        assertThat(loaded.getCreatedAt()).isNotNull();
    }

    @Test
    void clientNamesAreUniqueIgnoringCase() {
        savedClient("Acme");

        assertThat(clients.existsByNameIgnoreCase("ACME")).isTrue();
        assertThatThrownBy(() -> savedClient("acme"))
                .isInstanceOfSatisfying(DataIntegrityViolationException.class, exception -> {
                    DataConstraintViolationException translated = translator.translate(exception);
                    assertThat(translated.getType()).isEqualTo(ConstraintViolationType.UNIQUE);
                    assertThat(translated.getConstraint()).contains(DatabaseConstraint.CLIENT_NAME_UNIQUE);
                });
    }

    @Test
    void optimisticLockingVersionIsIncrementedOnUpdate() {
        Client client = savedClient("Acme");
        long initialVersion = client.getVersion();

        client.suspend();
        clients.saveAndFlush(client);

        assertThat(client.getVersion()).isEqualTo(initialVersion + 1);
    }

    @Test
    void apiKeyIsFoundByHashAndRevocationPersists() {
        Client client = savedClient("Acme");
        ApiKey key = apiKeys.saveAndFlush(new ApiKey(client, "ci", "gk_abcd", HASH, null));

        key.revoke(Instant.now().truncatedTo(ChronoUnit.MICROS));
        apiKeys.saveAndFlush(key);
        entityManager.clear();

        ApiKey loaded = apiKeys.findByKeyHash(HASH).orElseThrow();
        assertThat(loaded.getStatus()).isEqualTo(ApiKeyStatus.REVOKED);
        assertThat(loaded.getRevokedAt()).isNotNull();
        assertThat(apiKeys.findAllByClient_IdOrderByCreatedAtDesc(client.getId())).hasSize(1);
    }

    @Test
    void lastUsedAtWrittenByTheGatewayIsNotOverwrittenByAdminUpdates() {
        Client client = savedClient("Acme");
        ApiKey key = apiKeys.saveAndFlush(new ApiKey(client, "ci", "gk_abcd", HASH, null));
        jdbcTemplate.update("UPDATE api_keys SET last_used_at = now() WHERE id = ?", key.getId());

        key.revoke(Instant.now());
        apiKeys.saveAndFlush(key);

        Integer stillSet = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM api_keys WHERE id = ? AND last_used_at IS NOT NULL", Integer.class, key.getId());
        assertThat(stillSet).isOne();
    }

    @Test
    void revokedStatusWithoutTimestampIsRejectedByTheDatabase() {
        Client client = savedClient("Acme");

        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO api_keys (client_id, name, key_prefix, key_hash, status) VALUES (?, 'k', 'gk_abcd', ?, 'REVOKED')",
                client.getId(), HASH))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_api_keys_revocation_consistent");
    }

    @Test
    void accessGrantsAreStoredAndCascadeWhenTheClientIsDeleted() {
        Client client = savedClient("Acme");
        BackendService service = savedService("orders");
        accessGrants.saveAndFlush(new ClientServiceAccess(client, service, null));
        entityManager.clear();

        assertThat(accessGrants.findAllById_ClientId(client.getId())).hasSize(1);

        jdbcTemplate.update("DELETE FROM clients WHERE id = ?", client.getId());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM client_service_access WHERE service_id = ?", Integer.class, service.getId()))
                .isZero();
    }

    @Test
    void duplicateAccessGrantIsTranslated() {
        Client client = savedClient("Acme");
        BackendService service = savedService("orders");
        accessGrants.saveAndFlush(new ClientServiceAccess(client, service, null));
        entityManager.clear();

        Client reloadedClient = clients.findById(client.getId()).orElseThrow();
        BackendService reloadedService = services.findById(service.getId()).orElseThrow();

        assertThatThrownBy(() -> accessGrants.saveAndFlush(
                new ClientServiceAccess(reloadedClient, reloadedService, null)))
                .isInstanceOfSatisfying(DataIntegrityViolationException.class, exception ->
                        assertThat(translator.translate(exception).getConstraint())
                                .contains(DatabaseConstraint.ACCESS_GRANT_UNIQUE));
    }

    @Test
    void rateLimitScopeIsUniqueEvenWhenOneSideIsNull() {
        Client client = savedClient("Acme");
        rateLimits.saveAndFlush(new RateLimitConfig(client, null, 100, 10, 1));

        assertThat(rateLimits.findByScope(client.getId(), null)).isPresent();
        assertThatThrownBy(() -> rateLimits.saveAndFlush(new RateLimitConfig(client, null, 50, 5, 1)))
                .isInstanceOfSatisfying(DataIntegrityViolationException.class, exception ->
                        assertThat(translator.translate(exception).getConstraint())
                                .contains(DatabaseConstraint.RATE_LIMIT_SCOPE_UNIQUE));
    }

    @Test
    void rateLimitPolicyWithoutScopeIsRejectedByTheDatabase() {
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO rate_limit_configs (burst_capacity, replenish_tokens, replenish_period_seconds) VALUES (1, 1, 1)"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_rate_limit_configs_scope_present");
    }

    @Test
    void enabledServicesAreListedByPathPrefix() {
        savedService("payments");
        BackendService disabled = savedService("orders");
        disabled.disable();
        services.saveAndFlush(disabled);

        assertThat(services.findAllByEnabledTrueOrderByPathPrefixAsc())
                .extracting(BackendService::getRouteId)
                .containsExactly("payments");
        assertThat(services.findByRouteId("orders")).isPresent();
    }

    @Test
    void everyRequestOutcomeIsAcceptedByTheDatabaseAndReadBack() {
        UUID clientId = UUID.randomUUID();
        for (RequestOutcome outcome : RequestOutcome.values()) {
            jdbcTemplate.update("""
                    INSERT INTO request_logs (request_id, client_id, method, path, status_code, outcome,
                                              latency_ms, client_ip, gateway_instance)
                    VALUES (?, ?, 'GET', '/x', 200, ?, 1, CAST(? AS inet), 'gateway-1')
                    """, UUID.randomUUID(), clientId, outcome.name(), "203.0.113.7");
        }

        Instant now = Instant.now();
        var page = requestLogs.findByClientIdAndCreatedAtGreaterThanEqualAndCreatedAtLessThan(
                clientId, now.minus(1, ChronoUnit.HOURS), now.plus(1, ChronoUnit.HOURS), PageRequest.of(0, 100));

        assertThat(page.getTotalElements()).isEqualTo(RequestOutcome.values().length);
        assertThat(page.getContent()).allSatisfy(log -> assertThat(log.getClientIp()).isEqualTo("203.0.113.7"));
    }

    @Test
    void unknownRequestOutcomeIsRejectedByTheDatabase() {
        assertThatThrownBy(() -> jdbcTemplate.update("""
                INSERT INTO request_logs (request_id, method, path, status_code, outcome, latency_ms, gateway_instance)
                VALUES (?, 'GET', '/x', 200, 'NOT_AN_OUTCOME', 1, 'gateway-1')
                """, UUID.randomUUID()))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_request_logs_outcome");
    }
}
