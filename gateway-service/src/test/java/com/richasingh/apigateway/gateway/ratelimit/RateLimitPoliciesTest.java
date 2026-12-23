package com.richasingh.apigateway.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.gateway.ratelimit.TokenBucketPolicy.Scope;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Which policy applies to a client and service, and which bucket it uses. */
class RateLimitPoliciesTest {

    private static final RateLimitProperties.DefaultPolicy DEFAULT_ON =
            new RateLimitProperties.DefaultPolicy(true, 50, 10, 1);
    private static final RateLimitProperties.DefaultPolicy DEFAULT_OFF =
            new RateLimitProperties.DefaultPolicy(false, 50, 10, 1);

    private final UUID client = UUID.randomUUID();
    private final UUID otherClient = UUID.randomUUID();
    private final UUID service = UUID.randomUUID();
    private final UUID otherService = UUID.randomUUID();

    private final RateLimitPolicyRecord clientAndService = policy(client, service, 1);
    private final RateLimitPolicyRecord clientWide = policy(client, null, 2);
    private final RateLimitPolicyRecord serviceWide = policy(null, service, 3);

    private static RateLimitPolicyRecord policy(UUID clientId, UUID serviceId, int capacity) {
        return new RateLimitPolicyRecord(UUID.randomUUID(), clientId, serviceId, capacity, 1, 60);
    }

    @Test
    void theMostSpecificPolicyWins() {
        RateLimitPolicies all = RateLimitPolicies.of(List.of(serviceWide, clientWide, clientAndService), DEFAULT_ON);

        assertThat(all.resolve(client, service).orElseThrow().policy())
                .extracting(TokenBucketPolicy::scope, TokenBucketPolicy::burstCapacity)
                .containsExactly(Scope.CLIENT_SERVICE, 1);
        assertThat(all.resolve(client, otherService).orElseThrow().policy())
                .extracting(TokenBucketPolicy::scope, TokenBucketPolicy::burstCapacity)
                .containsExactly(Scope.CLIENT, 2);
        assertThat(all.resolve(otherClient, service).orElseThrow().policy())
                .extracting(TokenBucketPolicy::scope, TokenBucketPolicy::burstCapacity)
                .containsExactly(Scope.SERVICE, 3);
        assertThat(all.resolve(otherClient, otherService).orElseThrow().policy())
                .extracting(TokenBucketPolicy::scope, TokenBucketPolicy::burstCapacity)
                .containsExactly(Scope.DEFAULT, 50);
    }

    @Test
    void aClientPolicyBeatsAServicePolicy() {
        RateLimitPolicies policies = RateLimitPolicies.of(List.of(serviceWide, clientWide), DEFAULT_OFF);

        assertThat(policies.resolve(client, service).orElseThrow().policy().scope()).isEqualTo(Scope.CLIENT);
    }

    @Test
    void withoutAMatchingPolicyAndWithoutDefaultRequestsAreNotLimited() {
        RateLimitPolicies policies = RateLimitPolicies.of(List.of(clientAndService), DEFAULT_OFF);

        assertThat(policies.resolve(otherClient, otherService)).isEmpty();
        assertThat(policies.resolve(client, otherService)).isEmpty();
    }

    @Test
    void bucketsAreAlwaysPerClient() {
        RateLimitPolicies policies = RateLimitPolicies.of(List.of(serviceWide), DEFAULT_ON);

        String first = policies.resolve(client, service).orElseThrow().bucketKey();
        String second = policies.resolve(otherClient, service).orElseThrow().bucketKey();
        assertThat(first).isNotEqualTo(second).endsWith(client.toString());
        assertThat(second).endsWith(otherClient.toString());
        // Default buckets too: per client and per service.
        assertThat(policies.resolve(client, otherService).orElseThrow().bucketKey())
                .isNotEqualTo(policies.resolve(otherClient, otherService).orElseThrow().bucketKey())
                .isNotEqualTo(policies.resolve(client, UUID.randomUUID()).orElseThrow().bucketKey())
                .startsWith(RateLimitPolicies.KEY_PREFIX + "d:");
    }

    @Test
    void aClientWidePolicySharesOneBucketAcrossServices() {
        RateLimitPolicies policies = RateLimitPolicies.of(List.of(clientWide), DEFAULT_OFF);

        assertThat(policies.resolve(client, service).orElseThrow().bucketKey())
                .isEqualTo(policies.resolve(client, otherService).orElseThrow().bucketKey())
                .isEqualTo(RateLimitPolicies.KEY_PREFIX + "p:" + clientWide.policyId() + ":" + client);
    }

    @Test
    void anUpdatedPolicyKeepsItsBucketWithTheNewValues() {
        RateLimitPolicies before = RateLimitPolicies.of(List.of(clientWide), DEFAULT_OFF);
        RateLimitPolicyRecord updated = new RateLimitPolicyRecord(clientWide.policyId(), client, null, 9, 3, 30);
        RateLimitPolicies after = RateLimitPolicies.of(List.of(updated), DEFAULT_OFF);

        RateLimitPolicies.Resolved resolved = after.resolve(client, service).orElseThrow();
        assertThat(resolved.bucketKey()).isEqualTo(before.resolve(client, service).orElseThrow().bucketKey());
        assertThat(resolved.policy())
                .extracting(TokenBucketPolicy::burstCapacity, TokenBucketPolicy::replenishTokens,
                        TokenBucketPolicy::replenishPeriodSeconds)
                .containsExactly(9, 3, 30);
    }

    @Test
    void rowsOutsideTheBoundsAreSkippedAndTheRestStillApply() {
        RateLimitPolicyRecord zeroCapacity = new RateLimitPolicyRecord(UUID.randomUUID(), client, service, 0, 1, 1);
        RateLimitPolicyRecord hugeRefill = new RateLimitPolicyRecord(UUID.randomUUID(), client, null, 1, 100_001, 1);
        RateLimitPolicyRecord longPeriod = new RateLimitPolicyRecord(UUID.randomUUID(), null, service, 1, 1, 3_601);

        RateLimitPolicies policies = RateLimitPolicies.of(List.of(zeroCapacity, hugeRefill, longPeriod, serviceWide),
                DEFAULT_OFF);

        assertThat(policies.skipped()).isEqualTo(3);
        assertThat(policies.size()).isEqualTo(0 + 1);
        // Invalid rows never shadow a valid, less specific one.
        assertThat(policies.resolve(client, service).orElseThrow().policy().policyId())
                .isEqualTo(serviceWide.policyId());
    }

    @Test
    void aSecondPolicyForTheSameScopeIsSkipped() {
        RateLimitPolicyRecord duplicate = policy(client, service, 7);

        RateLimitPolicies policies = RateLimitPolicies.of(List.of(clientAndService, duplicate), DEFAULT_OFF);

        assertThat(policies.skipped()).isEqualTo(1);
        assertThat(policies.resolve(client, service).orElseThrow().policy().burstCapacity()).isEqualTo(1);
    }

    @Test
    void theDefaultPolicyCarriesNoIdAndStoredPoliciesAlwaysDo() {
        RateLimitPolicies policies = RateLimitPolicies.of(List.of(), DEFAULT_ON);

        TokenBucketPolicy defaults = policies.resolve(client, service).orElseThrow().policy();
        assertThat(defaults.policyId()).isNull();
        assertThat(defaults.replenishPeriodMillis()).isEqualTo(1_000);
    }
}
