package com.richasingh.apigateway.gateway.auth;

import com.richasingh.apigateway.gateway.clientcontext.ApiKeyCredential;
import com.richasingh.apigateway.gateway.clientcontext.ApiKeyCredentialRepository;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * In-memory cache of API-key credentials, keyed by the key's HMAC hash (never by the key itself).
 *
 * <ul>
 *   <li>A found key is kept for {@code gateway.auth.cache-ttl} (default 30 s); an unknown hash for
 *       {@code gateway.auth.negative-cache-ttl}. Revoked keys and suspended clients are cached as found, with their
 *       state: the decision is made on every request, so expiry is checked against the current time, not the time
 *       of loading.</li>
 *   <li>Evicted on {@code API_KEY_REVOKED} (by hash and key id) and {@code CLIENT_CHANGED} (all keys of the client),
 *       and cleared completely when an event may have been missed (see {@code ConfigChangeListener}).</li>
 *   <li>A database failure is not cached: the request fails with 503 and the next one tries again. Nothing stale is
 *       served after the TTL.</li>
 * </ul>
 */
@Component
public class CredentialCache {

    private final InvalidatableAsyncCache<String, Optional<ApiKeyCredential>> cache;
    private final ApiKeyCredentialRepository repository;
    private final GatewayAuthProperties properties;
    private final AtomicLong lookups = new AtomicLong();
    private final AtomicLong found = new AtomicLong();
    private final AtomicLong notFound = new AtomicLong();
    private final AtomicLong failures = new AtomicLong();

    public CredentialCache(ApiKeyCredentialRepository repository, GatewayAuthProperties properties) {
        this.repository = repository;
        this.properties = properties;
        this.cache = new InvalidatableAsyncCache<>(properties.cacheMaximumSize(), credential ->
                credential.isPresent() ? properties.cacheTtl() : properties.negativeCacheTtl());
    }

    /** The credential for a key hash, from the cache or with one indexed query; empty if no key has this hash. */
    public Mono<Optional<ApiKeyCredential>> find(String keyHash) {
        Objects.requireNonNull(keyHash, "keyHash");
        lookups.incrementAndGet();
        return cache.get(keyHash, hash -> repository.findByKeyHash(hash)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .timeout(properties.lookupTimeout())
                .doOnNext(credential -> (credential.isPresent() ? found : notFound).incrementAndGet())
                .doOnError(failure -> failures.incrementAndGet()));
    }

    /** Credential lookups requested (cache hits and database loads). */
    public long lookups() {
        return lookups.get();
    }

    /** Database loads that found a key. */
    public long loadsFound() {
        return found.get();
    }

    /** Database loads that found no key with the hash. */
    public long loadsNotFound() {
        return notFound.get();
    }

    /** Database loads that failed (not cached; the request got 503). */
    public long loadFailures() {
        return failures.get();
    }

    /** A cached credential for the hash, if one is already loaded; never queries the database. */
    public Optional<ApiKeyCredential> peek(String keyHash) {
        return cache.peek(keyHash).flatMap(credential -> credential);
    }

    /** {@code API_KEY_REVOKED}: forget the key, found by hash and/or id (either may be {@code null}). */
    public void evictKey(String keyHash, UUID apiKeyId) {
        cache.invalidateIf((hash, credential) -> hash.equals(keyHash)
                || credential.map(c -> c.apiKeyId().equals(apiKeyId)).orElse(false));
    }

    /** {@code CLIENT_CHANGED}: forget every key of the client ({@code null} = every key). */
    public void evictClient(UUID clientId) {
        if (clientId == null) {
            evictAll();
            return;
        }
        cache.invalidateIf((hash, credential) -> credential.map(c -> c.clientId().equals(clientId)).orElse(false));
    }

    public void evictAll() {
        cache.invalidateAll();
    }

    long loadCount() {
        return cache.loadCount();
    }
}
