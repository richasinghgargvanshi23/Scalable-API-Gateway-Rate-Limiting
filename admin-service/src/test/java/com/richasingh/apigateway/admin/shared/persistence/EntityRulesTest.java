package com.richasingh.apigateway.admin.shared.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.richasingh.apigateway.admin.access.ClientServiceAccess;
import com.richasingh.apigateway.admin.adminuser.AdminRole;
import com.richasingh.apigateway.admin.adminuser.AdminUser;
import com.richasingh.apigateway.admin.apikey.ApiKey;
import com.richasingh.apigateway.admin.backendservice.BackendService;
import com.richasingh.apigateway.admin.client.Client;
import com.richasingh.apigateway.admin.ratelimit.RateLimitConfig;
import com.richasingh.apigateway.admin.ratelimit.RateLimitConfigRepository;
import com.richasingh.apigateway.common.model.ApiKeyStatus;
import com.richasingh.apigateway.common.model.ClientStatus;
import com.richasingh.apigateway.common.model.RateLimitFailMode;
import java.time.Instant;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.mockito.Mockito;

/**
 * Domain rules enforced by the entities themselves (no database).
 */
class EntityRulesTest {

    private static final String HASH = "a".repeat(64);

    @Nested
    class AdminUserRules {

        @Test
        void usernameIsTrimmedAndLowerCased() {
            AdminUser user = new AdminUser("  Richa.Admin ", "$2a$12$hash", AdminRole.ADMIN);

            assertThat(user.getUsername()).isEqualTo("richa.admin");
            assertThat(user.isEnabled()).isTrue();
            assertThat(user.getFailedLoginAttempts()).isZero();
        }

        @Test
        void lockoutIsRecordedAndClearedBySuccessfulLogin() {
            AdminUser user = new AdminUser("richa", "$2a$12$hash", AdminRole.ADMIN);
            Instant lockedUntil = Instant.parse("2026-12-22T10:15:00Z");
            Instant loginTime = Instant.parse("2026-12-22T10:20:00Z");

            user.recordLockout(5, lockedUntil);
            assertThat(user.getFailedLoginAttempts()).isEqualTo(5);
            assertThat(user.getLockedUntil()).isEqualTo(lockedUntil);

            user.recordSuccessfulLogin(loginTime);
            assertThat(user.getLastLoginAt()).isEqualTo(loginTime);
            assertThat(user.getFailedLoginAttempts()).isZero();
            assertThat(user.getLockedUntil()).isNull();
        }

        @Test
        void lockoutRejectsInvalidValues() {
            AdminUser user = new AdminUser("richa", "$2a$12$hash", AdminRole.ADMIN);

            assertThatIllegalArgumentException().isThrownBy(() -> user.recordLockout(-1, Instant.EPOCH));
            assertThatNullPointerException().isThrownBy(() -> user.recordLockout(5, null));
            assertThatNullPointerException().isThrownBy(() -> user.recordSuccessfulLogin(null));
        }
    }

    @Nested
    class ClientRules {

        @Test
        void newClientIsActiveAndBlankOptionalValuesBecomeNull() {
            Client client = new Client(" Acme ", "  ", "", null);

            assertThat(client.getName()).isEqualTo("Acme");
            assertThat(client.getDescription()).isNull();
            assertThat(client.getContactEmail()).isNull();
            assertThat(client.getStatus()).isEqualTo(ClientStatus.ACTIVE);
        }

        @Test
        void suspendAndActivateAreIdempotent() {
            Client client = new Client("Acme", null, null, null);

            client.suspend();
            client.suspend();
            assertThat(client.isActive()).isFalse();

            client.activate();
            client.activate();
            assertThat(client.getStatus()).isEqualTo(ClientStatus.ACTIVE);
        }
    }

    @Nested
    class ApiKeyRules {

        @Test
        void revokingSetsStatusAndTimestamp() {
            ApiKey key = new ApiKey(new Client("Acme", null, null, null), "ci", "gk_abcd", HASH, null);
            Instant now = Instant.parse("2026-12-21T10:00:00Z");

            key.revoke(now);

            assertThat(key.getStatus()).isEqualTo(ApiKeyStatus.REVOKED);
            assertThat(key.getRevokedAt()).isEqualTo(now);
        }

        @Test
        void aKeyCannotBeRevokedTwice() {
            ApiKey key = new ApiKey(new Client("Acme", null, null, null), "ci", "gk_abcd", HASH, null);
            key.revoke(Instant.parse("2026-12-21T10:00:00Z"));

            assertThatIllegalStateException()
                    .isThrownBy(() -> key.revoke(Instant.parse("2026-12-21T11:00:00Z")));
            assertThat(key.getRevokedAt()).isEqualTo(Instant.parse("2026-12-21T10:00:00Z"));
        }

        @Test
        void aKeyNeedsAClient() {
            assertThatNullPointerException().isThrownBy(() -> new ApiKey(null, "ci", "gk_abcd", HASH, null));
        }
    }

    @Nested
    class BackendServiceRules {

        @Test
        void newServiceUsesSafeDefaults() {
            BackendService service = new BackendService("Orders", "orders", "/api/orders", "http://orders:8080");

            assertThat(service.isEnabled()).isTrue();
            assertThat(service.isRetryEnabled()).isTrue();
            assertThat(service.getRateLimitFailMode()).isEqualTo(RateLimitFailMode.OPEN);
            assertThat(service.getStripPrefix()).isZero();
            assertThat(service.getConnectTimeoutMs()).isEqualTo(BackendService.DEFAULT_CONNECT_TIMEOUT_MS);
            assertThat(service.getResponseTimeoutMs()).isEqualTo(BackendService.DEFAULT_RESPONSE_TIMEOUT_MS);
        }

        @Test
        void failModeIsRequired() {
            BackendService service = new BackendService("Orders", "orders", "/api/orders", "http://orders:8080");

            assertThatNullPointerException().isThrownBy(() -> service.changeResilience(false, null));
        }
    }

    @Nested
    class RateLimitConfigRules {

        @Test
        void aPolicyNeedsAtLeastOneScope() {
            assertThatIllegalArgumentException().isThrownBy(() -> new RateLimitConfig(null, null, 10, 5, 1));
        }

        @Test
        void aClientOnlyPolicyIsAllowed() {
            RateLimitConfig config = new RateLimitConfig(new Client("Acme", null, null, null), null, 10, 5, 1);

            assertThat(config.getService()).isNull();
            assertThat(config.getBurstCapacity()).isEqualTo(10);
            assertThat(config.isEnabled()).isTrue();
        }

        @Test
        void findByScopeRejectsAnEmptyScope() {
            RateLimitConfigRepository repository =
                    Mockito.mock(RateLimitConfigRepository.class, Answers.CALLS_REAL_METHODS);

            assertThatIllegalArgumentException().isThrownBy(() -> repository.findByScope(null, null));
        }
    }

    @Nested
    class AccessGrantRules {

        @Test
        void aGrantRequiresPersistedClientAndService() {
            Client unsavedClient = new Client("Acme", null, null, null);
            BackendService unsavedService =
                    new BackendService("Orders", "orders", "/api/orders", "http://orders:8080");

            assertThatNullPointerException()
                    .isThrownBy(() -> new ClientServiceAccess(unsavedClient, unsavedService, null))
                    .withMessageContaining("persisted");
        }
    }
}
