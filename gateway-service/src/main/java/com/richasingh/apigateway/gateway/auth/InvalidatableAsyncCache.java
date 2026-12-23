package com.richasingh.apigateway.gateway.auth;

import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiPredicate;
import java.util.function.Function;
import reactor.core.publisher.Mono;

/**
 * A Caffeine {@link AsyncCache} with the guarantees the authentication caches need (architecture section 7.3):
 *
 * <ol>
 *   <li><b>One load per key at a time.</b> Concurrent requests for the same uncached key share a single
 *       database query (no stampede), and a cancelled request does not cancel the shared load.</li>
 *   <li><b>No stale result survives an invalidation.</b> Every invalidation increments a generation counter. A load
 *       that started before an invalidation and finishes after it still answers the requests that were already
 *       waiting for it, but its result is removed from the cache instead of being kept for the full TTL. Requests
 *       that arrive after the invalidation never join that load: the invalidation removes it from the map, so they
 *       start a new one that reads the committed change.</li>
 *   <li><b>Failures are never reused.</b> A failed load (database error, timeout) answers the requests waiting for
 *       it with the error and expires at once, so the next request tries again. It is stored as a failed result
 *       rather than a failed future, so Caffeine does not log a stack trace for every request during an outage.</li>
 * </ol>
 */
final class InvalidatableAsyncCache<K, V> {

    /** The outcome of one load: exactly one of the two fields is set. */
    private record Loaded<V>(V value, Throwable failure) {
    }

    private final AsyncCache<K, Loaded<V>> cache;
    private final AtomicLong generation = new AtomicLong();
    private final LongAdder loads = new LongAdder();

    /**
     * @param maximumSize maximum number of cached keys
     * @param timeToLive  how long a successfully loaded value is kept, decided per value
     */
    InvalidatableAsyncCache(long maximumSize, Function<V, Duration> timeToLive) {
        Objects.requireNonNull(timeToLive, "timeToLive");
        this.cache = Caffeine.newBuilder()
                .maximumSize(maximumSize)
                .expireAfter(Expiry.<K, Loaded<V>>creating((key, loaded) ->
                        loaded.failure() != null ? Duration.ZERO : timeToLive.apply(loaded.value())))
                .buildAsync();
    }

    /**
     * @param loader must emit exactly one non-null value; called only when the key is not cached or being loaded
     */
    Mono<V> get(K key, Function<K, Mono<V>> loader) {
        return Mono.defer(() -> Mono.fromFuture(cache.get(key, (k, executor) -> load(k, loader, executor)), true))
                .flatMap(loaded -> loaded.failure() != null ? Mono.error(loaded.failure()) : Mono.just(loaded.value()));
    }

    private CompletableFuture<Loaded<V>> load(K key, Function<K, Mono<V>> loader, Executor executor) {
        long startedIn = generation.get();
        loads.increment();
        CompletableFuture<Loaded<V>> result = new CompletableFuture<>();
        // Registered before the load starts, so it also runs if the load finishes before Caffeine stores the future.
        // The removal is handed to another thread: a load that completes synchronously runs this callback inside
        // Caffeine's compute for the same key, where a direct removal would be a recursive map update.
        result.thenRun(() -> {
            if (generation.get() != startedIn) {
                executor.execute(() -> cache.asMap().remove(key, result));
            }
        });
        loader.apply(key).single().subscribe(
                value -> result.complete(new Loaded<>(value, null)),
                failure -> result.complete(new Loaded<>(null, failure)));
        return result;
    }

    /** A completed, successfully loaded value, without starting a load. */
    Optional<V> peek(K key) {
        return loadedValue(cache.getIfPresent(key));
    }

    void invalidate(K key) {
        generation.incrementAndGet();
        cache.asMap().remove(key);
    }

    /**
     * Removes every entry whose key and loaded value match, and every entry still loading or failed (its value is
     * not known, so it might match).
     */
    void invalidateIf(BiPredicate<K, V> matches) {
        generation.incrementAndGet();
        cache.asMap().entrySet().removeIf(entry -> loadedValue(entry.getValue())
                .map(value -> matches.test(entry.getKey(), value))
                .orElse(true));
    }

    void invalidateAll() {
        generation.incrementAndGet();
        cache.asMap().clear();
    }

    private Optional<V> loadedValue(CompletableFuture<Loaded<V>> future) {
        if (future == null || !future.isDone() || future.isCompletedExceptionally()) {
            return Optional.empty();
        }
        Loaded<V> loaded = future.getNow(null);
        return loaded == null ? Optional.empty() : Optional.ofNullable(loaded.value());
    }

    /** Number of loads started (database queries), for tests and diagnostics. */
    long loadCount() {
        return loads.sum();
    }
}
