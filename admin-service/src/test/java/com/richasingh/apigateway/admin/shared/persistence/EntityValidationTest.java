package com.richasingh.apigateway.admin.shared.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.admin.adminuser.AdminRole;
import com.richasingh.apigateway.admin.adminuser.AdminUser;
import com.richasingh.apigateway.admin.apikey.ApiKey;
import com.richasingh.apigateway.admin.backendservice.BackendService;
import com.richasingh.apigateway.admin.client.Client;
import com.richasingh.apigateway.admin.ratelimit.RateLimitConfig;
import com.richasingh.apigateway.common.model.RateLimitBounds;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Bean Validation rules on the entities. They mirror the database CHECK constraints so that bad input is
 * rejected with a field-level message before any SQL is executed.
 */
class EntityValidationTest {

    private static final String HASH = "0123456789abcdef".repeat(4);

    private static ValidatorFactory factory;
    private static Validator validator;

    @BeforeAll
    static void createValidator() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterAll
    static void closeValidator() {
        factory.close();
    }

    private static Set<String> invalidFields(Object entity) {
        return validator.validate(entity).stream()
                .map(ConstraintViolation::getPropertyPath)
                .map(Object::toString)
                .collect(Collectors.toSet());
    }

    private static Client client() {
        return new Client("Acme", null, "ops@acme.example", null);
    }

    private static BackendService service(String pathPrefix, String targetUri) {
        return new BackendService("Orders", "orders", pathPrefix, targetUri);
    }

    @Test
    void validEntitiesHaveNoViolations() {
        assertThat(invalidFields(new AdminUser("richa", "$2a$12$hash", AdminRole.ADMIN))).isEmpty();
        assertThat(invalidFields(client())).isEmpty();
        assertThat(invalidFields(new ApiKey(client(), "ci", "gk_abcd", HASH, null))).isEmpty();
        assertThat(invalidFields(service("/api/orders", "http://orders:8080"))).isEmpty();
        assertThat(invalidFields(new RateLimitConfig(client(), null, 100, 10, 1))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ab", "has space", "UPPER!", "xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"})
    void invalidUsernamesAreRejected(String username) {
        // The constructor lower-cases, so "UPPER!" is still rejected for the '!'.
        assertThat(invalidFields(new AdminUser(username, "$2a$12$hash", AdminRole.ADMIN))).contains("username");
    }

    @Test
    void malformedContactEmailIsRejected() {
        assertThat(invalidFields(new Client("Acme", null, "not-an-email", null))).contains("contactEmail");
    }

    @Test
    void blankClientNameIsRejected() {
        assertThat(invalidFields(new Client("   ", null, null, null))).contains("name");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ABCDEF", "short", "gggggggggggggggggggggggggggggggggggggggggggggggggggggggggggggggg"})
    void invalidKeyHashesAreRejected(String keyHash) {
        assertThat(invalidFields(new ApiKey(client(), "ci", "gk_abcd", keyHash, null))).contains("keyHash");
    }

    @ParameterizedTest
    @ValueSource(strings = {"api/orders", "/", "/api/", "/API/orders", "/api//orders", "/api/orders?x=1"})
    void invalidPathPrefixesAreRejected(String pathPrefix) {
        assertThat(invalidFields(service(pathPrefix, "http://orders:8080"))).contains("pathPrefix");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ftp://orders", "file:///etc/passwd", "orders:8080", "http://", "http:///path"})
    void nonHttpOrHostlessTargetUrisAreRejected(String targetUri) {
        assertThat(invalidFields(service("/api/orders", targetUri))).contains("targetUri");
    }

    @Test
    void outOfRangeTimeoutsAndStripPrefixAreRejected() {
        BackendService service = service("/api/orders", "https://orders.internal");
        service.changeTimeouts(99, 120_001);
        service.changeRouting("/api/orders", "https://orders.internal", (short) 11);

        assertThat(invalidFields(service))
                .contains("connectTimeoutMs", "responseTimeoutMs", "stripPrefix");
    }

    @Test
    void rateLimitBoundsAreEnforced() {
        RateLimitConfig tooLarge = new RateLimitConfig(client(), null,
                RateLimitBounds.MAX_BURST_CAPACITY + 1,
                RateLimitBounds.MAX_REPLENISH_TOKENS + 1,
                RateLimitBounds.MAX_REPLENISH_PERIOD_SECONDS + 1);
        RateLimitConfig zero = new RateLimitConfig(client(), null, 0, 0, 0);

        assertThat(invalidFields(tooLarge))
                .containsExactlyInAnyOrder("burstCapacity", "replenishTokens", "replenishPeriodSeconds");
        assertThat(invalidFields(zero))
                .containsExactlyInAnyOrder("burstCapacity", "replenishTokens", "replenishPeriodSeconds");
    }

    @Test
    void rateLimitBoundsAreInclusive() {
        RateLimitConfig atMaximum = new RateLimitConfig(client(), null,
                RateLimitBounds.MAX_BURST_CAPACITY,
                RateLimitBounds.MAX_REPLENISH_TOKENS,
                RateLimitBounds.MAX_REPLENISH_PERIOD_SECONDS);

        assertThat(invalidFields(atMaximum)).isEmpty();
    }
}
