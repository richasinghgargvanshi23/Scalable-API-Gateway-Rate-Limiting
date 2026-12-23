package com.richasingh.apigateway.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.test.scheduler.VirtualTimeScheduler;

/** Reloads are serialized and coalesced; a failed reload keeps the previous policies. */
class RateLimitPolicyStoreTest {

    private final RateLimitPolicyRepository repository = mock(RateLimitPolicyRepository.class);
    private final RateLimitPolicyStore store = new RateLimitPolicyStore(repository, RateLimitSettingsTest.defaults());
    private final List<Sinks.Many<RateLimitPolicyRecord>> loads = new ArrayList<>();

    private static RateLimitPolicyRecord policy(int capacity) {
        return new RateLimitPolicyRecord(UUID.randomUUID(), UUID.randomUUID(), null, capacity, 1, 60);
    }

    /** Every query returns a new, manually completed result. */
    private void controlledQueries() {
        when(repository.findAllEnabled()).thenAnswer(invocation -> {
            Sinks.Many<RateLimitPolicyRecord> sink = Sinks.many().unicast().onBackpressureBuffer();
            loads.add(sink);
            return sink.asFlux();
        });
    }

    private static void complete(Sinks.Many<RateLimitPolicyRecord> load, RateLimitPolicyRecord... rows) {
        for (RateLimitPolicyRecord row : rows) {
            load.tryEmitNext(row);
        }
        load.tryEmitComplete();
    }

    @Test
    void nothingIsLoadedBeforeTheFirstSuccessfulQuery() {
        controlledQueries();
        assertThat(store.current()).isEmpty();

        store.refresh();
        assertThat(store.current()).isEmpty();
        complete(loads.getFirst(), policy(5));

        assertThat(store.current()).hasValueSatisfying(policies -> assertThat(policies.size()).isEqualTo(1));
        assertThat(store.completedLoads()).isEqualTo(1);
    }

    @Test
    void refreshesDuringALoadCauseExactlyOneMoreLoadAfterIt() {
        controlledQueries();
        store.refresh();
        store.refresh();
        store.refresh();
        assertThat(loads).hasSize(1);

        // The first load finished with data read before the change; it must not be the final state.
        complete(loads.get(0), policy(1));
        assertThat(loads).hasSize(2);
        complete(loads.get(1), policy(1), policy(2));

        assertThat(loads).hasSize(2);
        assertThat(store.current().orElseThrow().size()).isEqualTo(2);
        assertThat(store.completedLoads()).isEqualTo(2);
    }

    @Test
    void aFailedReloadKeepsThePreviousPolicies() {
        when(repository.findAllEnabled()).thenReturn(Flux.just(policy(1), policy(2)));
        store.refresh();
        assertThat(store.current().orElseThrow().size()).isEqualTo(2);

        when(repository.findAllEnabled()).thenReturn(Flux.error(new DataAccessResourceFailureException("down")));
        store.refresh();

        assertThat(store.current().orElseThrow().size()).isEqualTo(2);
        assertThat(store.completedLoads()).isEqualTo(1);

        // And the next refresh works again.
        when(repository.findAllEnabled()).thenReturn(Flux.just(policy(1)));
        store.refresh();
        assertThat(store.current().orElseThrow().size()).isEqualTo(1);
    }

    // Ordering guard. Loads through refresh() never overlap, so the guard is exercised directly with results that
    // arrive in reverse order of their sequence numbers.

    private static RateLimitPolicies policies(RateLimitPolicyRecord... rows) {
        return RateLimitPolicies.of(List.of(rows), RateLimitSettingsTest.defaults().defaultPolicy());
    }

    @Test
    void eachLoadTakesItsSequenceNumberBeforeItQueriesTheDatabase() {
        List<Long> startedAtQuery = new ArrayList<>();
        when(repository.findAllEnabled()).thenAnswer(invocation -> {
            startedAtQuery.add(store.startedLoads());
            return Flux.just(policy(1));
        });

        store.refresh();
        store.refresh();

        assertThat(startedAtQuery).containsExactly(1L, 2L);
    }

    @Test
    void anOlderResultArrivingAfterANewerOneIsDiscarded() {
        RateLimitPolicies newer = policies(policy(1), policy(2));
        RateLimitPolicies older = policies(policy(1));

        assertThat(store.applyIfNewest(2, newer)).isTrue();
        assertThat(store.applyIfNewest(1, older)).isFalse();

        assertThat(store.current()).containsSame(newer);
        assertThat(store.includesChangesBefore(1)).isTrue();
    }

    @Test
    void resultsArrivingInOrderAreAllApplied() {
        RateLimitPolicies first = policies(policy(1));
        RateLimitPolicies second = policies(policy(1), policy(2));

        assertThat(store.applyIfNewest(1, first)).isTrue();
        assertThat(store.applyIfNewest(2, second)).isTrue();

        assertThat(store.current()).containsSame(second);
    }

    @Test
    void aFailedNewerLoadKeepsThePoliciesOfTheLastSuccessfulOne() {
        controlledQueries();
        store.refresh();
        complete(loads.get(0), policy(1));
        RateLimitPolicies lastGood = store.current().orElseThrow();

        store.refresh();
        loads.get(1).tryEmitError(new DataAccessResourceFailureException("down"));

        assertThat(store.current()).containsSame(lastGood);
        assertThat(store.failedLoads()).isEqualTo(1);
        // The failed load 2 is not counted as applied: changes made before it started are not yet included.
        assertThat(store.includesChangesBefore(1)).isFalse();
    }

    // Retry of a failed first load. The retry runs on a virtual-time scheduler, so time moves only when the test
    // advances it; the periodic refresh (60 s, real time) never fires during these tests.

    private final VirtualTimeScheduler virtualTime = VirtualTimeScheduler.create();
    private final RateLimitPolicyStore retryingStore =
            new RateLimitPolicyStore(repository, RateLimitSettingsTest.defaults(), virtualTime);

    private static final Duration DELAY = RateLimitPolicyStore.INITIAL_LOAD_RETRY_DELAY;

    @Test
    void aFailedFirstLoadIsRetriedAfterTheShortDelayNotTheRefreshInterval() {
        when(repository.findAllEnabled())
                .thenReturn(Flux.error(new DataAccessResourceFailureException("slow database")))
                .thenReturn(Flux.just(policy(1)));
        retryingStore.start();
        try {
            assertThat(retryingStore.current()).isEmpty();
            assertThat(retryingStore.failedLoads()).isEqualTo(1);

            virtualTime.advanceTimeBy(DELAY.minusMillis(1));
            verify(repository, times(1)).findAllEnabled();
            assertThat(retryingStore.current()).isEmpty();

            virtualTime.advanceTimeBy(Duration.ofMillis(1));
            verify(repository, times(2)).findAllEnabled();
            assertThat(retryingStore.current().orElseThrow().size()).isEqualTo(1);
        } finally {
            retryingStore.stop();
        }
    }

    @Test
    void theFirstLoadIsRetriedUntilItSucceedsAndThenNoMore() {
        when(repository.findAllEnabled())
                .thenReturn(Flux.error(new DataAccessResourceFailureException("down")))
                .thenReturn(Flux.error(new DataAccessResourceFailureException("down")))
                .thenReturn(Flux.error(new DataAccessResourceFailureException("down")))
                .thenReturn(Flux.just(policy(1), policy(2)));
        retryingStore.start();
        try {
            virtualTime.advanceTimeBy(DELAY.multipliedBy(3));
            verify(repository, times(4)).findAllEnabled();
            assertThat(retryingStore.current().orElseThrow().size()).isEqualTo(2);
            assertThat(retryingStore.failedLoads()).isEqualTo(3);

            // Loaded: no more retries, however much time passes on the retry scheduler.
            virtualTime.advanceTimeBy(DELAY.multipliedBy(10));
            verify(repository, times(4)).findAllEnabled();
        } finally {
            retryingStore.stop();
        }
    }

    @Test
    void aFailedReloadAfterASuccessfulLoadIsNotRetriedEarly() {
        when(repository.findAllEnabled())
                .thenReturn(Flux.just(policy(1)))
                .thenReturn(Flux.error(new DataAccessResourceFailureException("down")));
        retryingStore.start();
        try {
            retryingStore.refresh();
            assertThat(retryingStore.failedLoads()).isEqualTo(1);

            virtualTime.advanceTimeBy(DELAY.multipliedBy(5));
            verify(repository, times(2)).findAllEnabled();
            assertThat(retryingStore.current().orElseThrow().size()).isEqualTo(1);
        } finally {
            retryingStore.stop();
        }
    }

    @Test
    void stoppingCancelsAPendingRetry() {
        when(repository.findAllEnabled()).thenReturn(Flux.error(new DataAccessResourceFailureException("down")));
        retryingStore.start();
        retryingStore.stop();

        virtualTime.advanceTimeBy(DELAY.multipliedBy(5));
        verify(repository, times(1)).findAllEnabled();
    }

    @Test
    void aFailedLoadOfAStoreThatWasNeverStartedSchedulesNoRetry() {
        when(repository.findAllEnabled()).thenReturn(Flux.error(new DataAccessResourceFailureException("down")));
        retryingStore.refresh();

        virtualTime.advanceTimeBy(DELAY.multipliedBy(5));
        verify(repository, times(1)).findAllEnabled();
    }

    @Test
    void manyFailuresWhileARetryIsPendingScheduleOnlyOneRetry() {
        controlledQueries();
        retryingStore.start();
        try {
            loads.get(0).tryEmitError(new DataAccessResourceFailureException("down"));
            // Events arriving while the first load keeps failing: each failed load would ask for a retry.
            retryingStore.refresh();
            loads.get(1).tryEmitError(new DataAccessResourceFailureException("down"));
            retryingStore.refresh();
            loads.get(2).tryEmitError(new DataAccessResourceFailureException("down"));
            assertThat(loads).hasSize(3);

            virtualTime.advanceTimeBy(DELAY);
            assertThat(loads).hasSize(4);
            complete(loads.get(3), policy(1));
            assertThat(retryingStore.current()).isPresent();
        } finally {
            retryingStore.stop();
        }
    }
}
