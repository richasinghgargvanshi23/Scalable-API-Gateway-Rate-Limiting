package com.richasingh.apigateway.gateway.auth;

import com.richasingh.apigateway.gateway.clientcontext.AccessGrantRepository;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * In-memory cache of which enabled backend services each client may call ({@code client_service_access} joined
 * with {@code backend_services.enabled}), loaded per client on first use and kept for {@code gateway.auth.cache-ttl}.
 *
 * <p>Evicted per client on {@code ACCESS_CHANGED} and {@code CLIENT_CHANGED}; cleared completely on
 * {@code ROUTES_CHANGED} (a service may have been disabled or deleted), on an {@code ACCESS_CHANGED} without a
 * client (all grants of a service), and when an event may have been missed. A failed load is not cached.
 */
@Component
public class AccessGrantCache {

    private final InvalidatableAsyncCache<UUID, Set<UUID>> cache;
    private final AccessGrantRepository repository;
    private final GatewayAuthProperties properties;

    public AccessGrantCache(AccessGrantRepository repository, GatewayAuthProperties properties) {
        this.repository = repository;
        this.properties = properties;
        this.cache = new InvalidatableAsyncCache<>(properties.cacheMaximumSize(), grants -> properties.cacheTtl());
    }

    /** Ids of the enabled services the client has been granted. */
    public Mono<Set<UUID>> callableServices(UUID clientId) {
        Objects.requireNonNull(clientId, "clientId");
        return cache.get(clientId, id -> repository.findCallableServiceIds(id)
                .collect(Collectors.toUnmodifiableSet())
                .timeout(properties.lookupTimeout()));
    }

    /** Forget one client's grants ({@code null} = all clients). */
    public void evictClient(UUID clientId) {
        if (clientId == null) {
            evictAll();
        } else {
            cache.invalidate(clientId);
        }
    }

    public void evictAll() {
        cache.invalidateAll();
    }

    long loadCount() {
        return cache.loadCount();
    }
}
