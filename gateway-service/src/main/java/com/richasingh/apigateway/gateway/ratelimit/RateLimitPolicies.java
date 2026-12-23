package com.richasingh.apigateway.gateway.ratelimit;

import com.richasingh.apigateway.gateway.ratelimit.TokenBucketPolicy.Scope;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * An immutable snapshot of all enabled policies, and the rule that picks one per request (architecture section
 * 5.2). The most specific policy wins:
 *
 * <ol>
 *   <li>this client and this service,</li>
 *   <li>this client, any service,</li>
 *   <li>any client, this service,</li>
 *   <li>the configured default (if enabled), otherwise no limit.</li>
 * </ol>
 *
 * <p>Buckets are always per client: the bucket key contains the authenticated client's id, so no client (and no
 * unauthenticated caller) can use up another client's quota. A client-wide policy shares one bucket across all the
 * client's services; every other policy has one bucket per client and service.
 */
public final class RateLimitPolicies {

    static final String KEY_PREFIX = "apigw:rl:";

    private static final Logger log = LoggerFactory.getLogger(RateLimitPolicies.class);

    /** A policy chosen for one request, with the Redis key of the bucket it uses. */
    public record Resolved(TokenBucketPolicy policy, String bucketKey) {
    }

    private record ClientService(UUID clientId, UUID serviceId) {
    }

    private final Map<ClientService, TokenBucketPolicy> byClientAndService;
    private final Map<UUID, TokenBucketPolicy> byClient;
    private final Map<UUID, TokenBucketPolicy> byService;
    private final TokenBucketPolicy defaultPolicy;
    private final int skipped;

    private RateLimitPolicies(Map<ClientService, TokenBucketPolicy> byClientAndService,
                              Map<UUID, TokenBucketPolicy> byClient, Map<UUID, TokenBucketPolicy> byService,
                              TokenBucketPolicy defaultPolicy, int skipped) {
        this.byClientAndService = Map.copyOf(byClientAndService);
        this.byClient = Map.copyOf(byClient);
        this.byService = Map.copyOf(byService);
        this.defaultPolicy = defaultPolicy;
        this.skipped = skipped;
    }

    /**
     * Builds a snapshot. Rows that violate the bounds, or that would duplicate a scope, are skipped with a warning
     * (the database constraints make both impossible; this is a second line of defence, never an exception that
     * would leave the gateway without policies).
     */
    public static RateLimitPolicies of(List<RateLimitPolicyRecord> rows, RateLimitProperties.DefaultPolicy defaults) {
        Map<ClientService, TokenBucketPolicy> byClientAndService = new HashMap<>();
        Map<UUID, TokenBucketPolicy> byClient = new HashMap<>();
        Map<UUID, TokenBucketPolicy> byService = new HashMap<>();
        int skipped = 0;
        for (RateLimitPolicyRecord row : rows) {
            String problem = TokenBucketPolicy.boundsProblem(row.burstCapacity(), row.replenishTokens(),
                    row.replenishPeriodSeconds());
            if (problem != null) {
                log.warn("Ignoring rate-limit policy {}: {}", row.policyId(), problem);
                skipped++;
                continue;
            }
            Scope scope = row.clientId() != null
                    ? (row.serviceId() != null ? Scope.CLIENT_SERVICE : Scope.CLIENT)
                    : Scope.SERVICE;
            TokenBucketPolicy policy = new TokenBucketPolicy(row.policyId(), scope, row.burstCapacity(),
                    row.replenishTokens(), row.replenishPeriodSeconds());
            TokenBucketPolicy previous = switch (scope) {
                case CLIENT_SERVICE -> byClientAndService.putIfAbsent(
                        new ClientService(row.clientId(), row.serviceId()), policy);
                case CLIENT -> byClient.putIfAbsent(row.clientId(), policy);
                case SERVICE -> byService.putIfAbsent(row.serviceId(), policy);
                case DEFAULT -> throw new IllegalStateException("stored policies are never the default");
            };
            if (previous != null) {
                log.warn("Ignoring rate-limit policy {}: policy {} already has the same scope", row.policyId(),
                        previous.policyId());
                skipped++;
            }
        }
        TokenBucketPolicy defaultPolicy = defaults.enabled()
                ? new TokenBucketPolicy(null, Scope.DEFAULT, defaults.burstCapacity(), defaults.replenishTokens(),
                        defaults.replenishPeriodSeconds())
                : null;
        return new RateLimitPolicies(byClientAndService, byClient, byService, defaultPolicy, skipped);
    }

    /** The limit for this client on this service; empty means the request is not limited. */
    public Optional<Resolved> resolve(UUID clientId, UUID serviceId) {
        TokenBucketPolicy policy = byClientAndService.get(new ClientService(clientId, serviceId));
        if (policy != null) {
            return Optional.of(new Resolved(policy, policyKey(policy, clientId)));
        }
        policy = byClient.get(clientId);
        if (policy != null) {
            return Optional.of(new Resolved(policy, policyKey(policy, clientId)));
        }
        policy = byService.get(serviceId);
        if (policy != null) {
            return Optional.of(new Resolved(policy, policyKey(policy, clientId)));
        }
        if (defaultPolicy != null) {
            return Optional.of(new Resolved(defaultPolicy, KEY_PREFIX + "d:" + serviceId + ":" + clientId));
        }
        return Optional.empty();
    }

    /**
     * {@code apigw:rl:p:<policy id>:<client id>}: a policy keeps its bucket when its values are updated (the token
     * count is clamped to a lowered capacity), and a deleted policy's bucket is simply no longer used and expires.
     */
    private static String policyKey(TokenBucketPolicy policy, UUID clientId) {
        return KEY_PREFIX + "p:" + policy.policyId() + ":" + clientId;
    }

    public int size() {
        return byClientAndService.size() + byClient.size() + byService.size();
    }

    public int skipped() {
        return skipped;
    }
}
