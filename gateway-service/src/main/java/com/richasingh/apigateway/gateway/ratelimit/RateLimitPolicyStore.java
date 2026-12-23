package com.richasingh.apigateway.gateway.ratelimit;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/**
 * The gateway's in-memory copy of the enabled rate-limit policies. Requests resolve their policy here without any
 * I/O; the copy is replaced as a whole (never modified), so a request always sees one consistent snapshot.
 *
 * <p>Reloaded at startup, on {@code RATE_LIMITS_CHANGED} and other configuration events
 * ({@link #refresh()}, called by the configuration listener) and every {@code policy-refresh-interval}.
 * Reloads are serialized and coalesced: a refresh requested while a load is running starts one more load after it,
 * so the last change is always picked up. Each load also takes a sequence number when it starts, before it queries
 * the database, and its result is applied only if no load that started later has been applied already, so an older
 * result can never replace a newer one even if two loads were to overlap. If the database cannot be read, the
 * previous policies stay in use.
 *
 * <p>Until the first load has succeeded, a failed load is retried after {@link #INITIAL_LOAD_RETRY_DELAY} (at most
 * the refresh interval) instead of waiting for the next periodic refresh, so a slow or briefly unavailable database
 * at startup delays readiness by seconds, not by a whole {@code policy-refresh-interval}. Once policies have loaded,
 * a failed reload keeps them and the next event or periodic refresh tries again, as before.
 */
@Component
@EnableConfigurationProperties(RateLimitProperties.class)
public class RateLimitPolicyStore implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(RateLimitPolicyStore.class);

    /** Delay before a failed load is retried while no policies have been loaded yet. */
    static final Duration INITIAL_LOAD_RETRY_DELAY = Duration.ofSeconds(2);

    private final RateLimitPolicyRepository repository;
    private final RateLimitProperties properties;

    private final AtomicReference<RateLimitPolicies> current = new AtomicReference<>();
    /** Refresh requests not yet covered by a started load; non-zero while a load is running. */
    private final AtomicInteger pending = new AtomicInteger();
    private final AtomicLong completedLoads = new AtomicLong();
    private final AtomicLong failedLoads = new AtomicLong();
    private final AtomicLong lastSuccessEpochMillis = new AtomicLong();
    /** Sequence number of the last load started, and of the newest load whose result is in use. */
    private final AtomicLong startedLoads = new AtomicLong();
    private final AtomicLong appliedLoad = new AtomicLong();
    private volatile Disposable timer;
    /** The scheduled retry of a failed first load; at most one is pending. */
    private final AtomicReference<Disposable> initialLoadRetry = new AtomicReference<>();
    private final Scheduler retryScheduler;

    @Autowired
    public RateLimitPolicyStore(RateLimitPolicyRepository repository, RateLimitProperties properties) {
        this(repository, properties, Schedulers.parallel());
    }

    /** For tests: {@code retryScheduler} runs the delayed retry of a failed first load. */
    RateLimitPolicyStore(RateLimitPolicyRepository repository, RateLimitProperties properties,
                         Scheduler retryScheduler) {
        this.repository = repository;
        this.properties = properties;
        this.retryScheduler = retryScheduler;
    }

    /** The current policies; empty until the first successful load. */
    public Optional<RateLimitPolicies> current() {
        return Optional.ofNullable(current.get());
    }

    /** Asks for a reload; returns at once. */
    public void refresh() {
        if (pending.getAndIncrement() == 0) {
            load();
        }
    }

    private void load() {
        int covered = pending.get();
        long sequence = startedLoads.incrementAndGet();
        repository.findAllEnabled()
                .collectList()
                .timeout(properties.policyLoadTimeout())
                .map(rows -> RateLimitPolicies.of(rows, properties.defaultPolicy()))
                .doOnNext(policies -> {
                    completedLoads.incrementAndGet();
                    lastSuccessEpochMillis.set(System.currentTimeMillis());
                    applyIfNewest(sequence, policies);
                })
                .onErrorResume(failure -> {
                    failedLoads.incrementAndGet();
                    log.warn("Rate-limit policies could not be loaded ({}); {}", failure.getClass().getSimpleName(),
                            current.get() == null ? "requests use their service's fail mode until they load"
                                    : "the previously loaded policies stay in use");
                    if (current.get() == null) {
                        scheduleInitialLoadRetry();
                    }
                    return Mono.empty();
                })
                .doFinally(signal -> {
                    if (pending.addAndGet(-covered) != 0) {
                        load();
                    }
                })
                .subscribe();
    }

    /** Schedules one retry of the first load, unless one is pending already or the store is stopped. */
    private void scheduleInitialLoadRetry() {
        if (timer == null) {
            return;
        }
        Duration delay = INITIAL_LOAD_RETRY_DELAY.compareTo(properties.policyRefreshInterval()) < 0
                ? INITIAL_LOAD_RETRY_DELAY : properties.policyRefreshInterval();
        Disposable.Swap slot = Disposables.swap();
        if (!initialLoadRetry.compareAndSet(null, slot)) {
            return;
        }
        slot.update(Mono.delay(delay, retryScheduler).subscribe(tick -> {
            initialLoadRetry.compareAndSet(slot, null);
            if (current.get() == null && timer != null) {
                log.info("Retrying the first rate-limit policy load");
                refresh();
            }
        }));
    }

    /**
     * Puts the policies read by load number {@code sequence} in use, unless a load that started later has been
     * applied already; returns whether they were applied.
     */
    synchronized boolean applyIfNewest(long sequence, RateLimitPolicies policies) {
        if (sequence <= appliedLoad.get()) {
            log.debug("Rate-limit policy load {} finished after the newer load {}; its result is discarded", sequence,
                    appliedLoad.get());
            return false;
        }
        RateLimitPolicies previous = current.getAndSet(policies);
        appliedLoad.set(sequence);
        if (previous == null || previous.size() != policies.size() || policies.skipped() > 0) {
            log.info("Loaded {} rate-limit policies ({} skipped); default policy {}", policies.size(),
                    policies.skipped(), properties.defaultPolicy().enabled() ? "enabled" : "disabled");
        } else {
            log.debug("Reloaded {} rate-limit policies", policies.size());
        }
        return true;
    }

    /** Successful loads so far; for tests and diagnostics. */
    public long completedLoads() {
        return completedLoads.get();
    }

    /** Failed loads so far (the previous policies, if any, stayed in use). */
    public long failedLoads() {
        return failedLoads.get();
    }

    /** Number of policies in use (stored rows; the default policy is not counted); 0 before the first load. */
    public int activePolicies() {
        RateLimitPolicies policies = current.get();
        return policies == null ? 0 : policies.size();
    }

    /** Time of the last successful load in seconds since the epoch; 0 before the first one. */
    public double lastSuccessEpochSeconds() {
        return lastSuccessEpochMillis.get() / 1000.0;
    }

    /** Number of loads started so far; for tests. */
    public long startedLoads() {
        return startedLoads.get();
    }

    /**
     * Whether the policies in use come from a load that started after the given {@link #startedLoads()} value, so
     * they include every change committed before that value was read. An older load never overwrites the result
     * of a newer one ({@link #applyIfNewest}).
     */
    public boolean includesChangesBefore(long startedLoadsBefore) {
        return appliedLoad.get() > startedLoadsBefore;
    }

    @Override
    public void start() {
        // The timer is set first: a first load that fails at once must already see the store as running, so that
        // it schedules its retry. The first periodic tick is one whole interval away.
        timer = Flux.interval(properties.policyRefreshInterval())
                .onBackpressureDrop()
                .subscribe(tick -> refresh());
        refresh();
    }

    @Override
    public void stop() {
        Disposable task = timer;
        if (task != null) {
            task.dispose();
            timer = null;
        }
        Disposable retry = initialLoadRetry.getAndSet(null);
        if (retry != null) {
            retry.dispose();
        }
    }

    @Override
    public boolean isRunning() {
        return timer != null;
    }
}
