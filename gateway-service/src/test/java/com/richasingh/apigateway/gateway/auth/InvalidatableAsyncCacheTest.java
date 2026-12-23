package com.richasingh.apigateway.gateway.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

/** Load coalescing and the stale-load race guard of the authentication caches. */
class InvalidatableAsyncCacheTest {

    private final InvalidatableAsyncCache<String, String> cache = new InvalidatableAsyncCache<>(100,
            value -> Duration.ofMinutes(1));

    /** A loader whose answers the test releases one by one. */
    private static final class ControlledLoader implements Function<String, Mono<String>> {
        final List<Sinks.One<String>> pending = new CopyOnWriteArrayList<>();

        @Override
        public Mono<String> apply(String key) {
            Sinks.One<String> sink = Sinks.one();
            pending.add(sink);
            return sink.asMono();
        }

        void complete(int index, String value) {
            pending.get(index).tryEmitValue(value);
        }
    }

    @Test
    void concurrentRequestsForOneKeyShareASingleLoad() {
        ControlledLoader loader = new ControlledLoader();
        List<String> results = new CopyOnWriteArrayList<>();
        Flux.range(0, 50).parallel(8).runOn(Schedulers.parallel())
                .flatMap(i -> cache.get("k", loader).doOnNext(results::add))
                .subscribe();
        await().atMost(Duration.ofSeconds(5)).until(() -> loader.pending.size() == 1);

        loader.complete(0, "value");

        await().atMost(Duration.ofSeconds(5)).until(() -> results.size() == 50);
        assertThat(results).containsOnly("value");
        assertThat(cache.loadCount()).isEqualTo(1);
        assertThat(cache.get("k", loader).block()).isEqualTo("value");
        assertThat(cache.loadCount()).isEqualTo(1);
    }

    @Test
    void aLoadThatOverlapsAnInvalidationAnswersItsWaitersButIsNotCached() {
        ControlledLoader loader = new ControlledLoader();
        AtomicInteger delivered = new AtomicInteger();
        List<String> early = new CopyOnWriteArrayList<>();
        cache.get("k", loader).subscribe(value -> {
            early.add(value);
            delivered.incrementAndGet();
        });

        // The change is committed and announced while the first query is still running.
        cache.invalidate("k");
        // A request after the invalidation must not join the old load.
        List<String> late = new CopyOnWriteArrayList<>();
        cache.get("k", loader).subscribe(late::add);
        assertThat(loader.pending).hasSize(2);

        loader.complete(0, "before-revocation");
        loader.complete(1, "after-revocation");

        assertThat(early).containsExactly("before-revocation");
        assertThat(late).containsExactly("after-revocation");
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(cache.get("k", loader).block()).isEqualTo("after-revocation"));
        assertThat(cache.loadCount()).isEqualTo(2);
    }

    @Test
    void anInvalidationOfAnotherKeyDuringALoadStillPreventsCachingThatLoad() {
        ControlledLoader loader = new ControlledLoader();
        cache.get("k", loader).subscribe();

        // invalidateAll and invalidateIf may miss an entry that is being inserted; the generation catches it.
        cache.invalidate("other");
        loader.complete(0, "maybe-stale");

        await().atMost(Duration.ofSeconds(5)).until(() -> cache.peek("k").isEmpty());
        cache.get("k", loader).subscribe();
        assertThat(cache.loadCount()).isEqualTo(2);
    }

    @Test
    void invalidateIfRemovesMatchingAndInFlightEntriesOnly() {
        cache.get("keep", key -> Mono.just("client-a")).block();
        cache.get("drop", key -> Mono.just("client-b")).block();
        ControlledLoader loader = new ControlledLoader();
        cache.get("loading", loader).subscribe();

        cache.invalidateIf((key, value) -> value.equals("client-b"));

        assertThat(cache.peek("keep")).contains("client-a");
        assertThat(cache.peek("drop")).isEmpty();
        assertThat(cache.peek("loading")).isEmpty();
        loader.complete(0, "client-c");
        assertThat(cache.peek("loading")).isEmpty();
    }

    @Test
    void failedLoadsAreNotCached() {
        AtomicInteger calls = new AtomicInteger();
        Function<String, Mono<String>> failingOnce = key -> calls.getAndIncrement() == 0
                ? Mono.error(new IllegalStateException("database down"))
                : Mono.just("recovered");

        assertThat(cache.get("k", failingOnce).onErrorReturn("failed").block()).isEqualTo("failed");
        assertThat(cache.peek("k")).isEmpty();
        assertThat(cache.get("k", failingOnce).block()).isEqualTo("recovered");
        assertThat(calls).hasValue(2);
        assertThat(cache.peek("k")).contains("recovered");
    }

    @Test
    void aCancelledRequestDoesNotCancelTheSharedLoad() {
        ControlledLoader loader = new ControlledLoader();
        Disposable impatient = cache.get("k", loader).subscribe();
        List<String> patient = new CopyOnWriteArrayList<>();
        cache.get("k", loader).subscribe(patient::add);

        impatient.dispose();
        loader.complete(0, "value");

        assertThat(patient).containsExactly("value");
        assertThat(cache.peek("k")).contains("value");
    }

    @Test
    void waitersOfAFailedLoadAllReceiveTheError() {
        ControlledLoader loader = new ControlledLoader();
        List<String> outcomes = new CopyOnWriteArrayList<>();
        IntStream.range(0, 3).forEach(i -> cache.get("k", loader)
                .subscribe(outcomes::add, error -> outcomes.add("error:" + error.getMessage())));

        loader.pending.getFirst().tryEmitError(new IllegalStateException("timeout"));

        assertThat(outcomes).containsExactly("error:timeout", "error:timeout", "error:timeout");
        assertThat(cache.loadCount()).isEqualTo(1);
    }

    @Test
    void eachValueGetsItsOwnTimeToLive() {
        InvalidatableAsyncCache<String, String> shortForMisses = new InvalidatableAsyncCache<>(100,
                value -> value.isEmpty() ? Duration.ofMillis(50) : Duration.ofMinutes(1));
        shortForMisses.get("hit", key -> Mono.just("found")).block();
        shortForMisses.get("miss", key -> Mono.just("")).block();

        await().atMost(Duration.ofSeconds(5)).until(() -> shortForMisses.peek("miss").isEmpty());
        assertThat(shortForMisses.peek("hit")).contains("found");
    }

    @Test
    void peekNeverStartsALoad() {
        assertThat(cache.peek("k")).isEmpty();
        assertThat(cache.loadCount()).isZero();
        IntStream.range(0, 3).forEach(i -> cache.get("k", key -> Mono.just("v")).block());
        assertThat(cache.peek("k")).contains("v");
        cache.invalidateAll();
        assertThat(cache.peek("k")).isEmpty();
    }
}
