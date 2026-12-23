package com.richasingh.apigateway.gateway.events;

import com.richasingh.apigateway.common.event.ConfigChangeEvent;
import com.richasingh.apigateway.common.event.ConfigChangeType;
import com.richasingh.apigateway.gateway.auth.AccessGrantCache;
import com.richasingh.apigateway.gateway.auth.CredentialCache;
import com.richasingh.apigateway.gateway.ratelimit.RateLimitPolicyStore;
import com.richasingh.apigateway.gateway.routing.RouteRefreshScheduler;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.redis.connection.ReactiveSubscription;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.util.retry.Retry;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Applies configuration changes committed through admin-service to this gateway instance (architecture section 7.3).
 *
 * <ol>
 *   <li><b>Events</b> on {@value ConfigChangeEvent#CHANNEL}: targeted eviction within milliseconds.
 *     <ul>
 *       <li>{@code API_KEY_REVOKED}: the key (by hash and id) leaves the credential cache.</li>
 *       <li>{@code CLIENT_CHANGED}: all keys and grants of the client (suspension, re-activation, deletion).</li>
 *       <li>{@code ACCESS_CHANGED}: the client's grants, or all grants when the event names only a service.</li>
 *       <li>{@code ROUTES_CHANGED}: routes are reloaded and all grants are dropped (a service may be disabled).</li>
 *       <li>{@code RATE_LIMITS_CHANGED}: the rate-limit policies are reloaded.</li>
 *     </ul></li>
 *   <li><b>Version counter</b> {@value ConfigChangeEvent#VERSION_KEY}, polled every
 *       {@code version-poll-interval}: if it moves ahead and the matching event has not arrived within
 *       {@code missed-event-grace}, an event was lost; all caches are cleared and routes and rate-limit policies reloaded. The same happens
 *       when an event's version skips a number, when the subscription has to be re-established, and when the counter
 *       goes backwards (Redis lost its data).</li>
 *   <li><b>Cache TTL</b> ({@code gateway.auth.cache-ttl}) bounds staleness when Redis is unreachable.</li>
 * </ol>
 *
 * <p>The subscription is opened before the first version read, so no change can fall between the two. Redis
 * failures never affect request handling: the subscription is retried with backoff and polling continues.
 *
 * <p><b>Startup order.</b> admin-service commits a change to PostgreSQL first and increments the version counter
 * after that, so every change up to version <i>v</i> is in the database before <i>v</i> can be read. The listener
 * therefore reads the version <i>baseline</i> during {@link #start()}, synchronously and before anything loads
 * configuration: it starts in {@link #PHASE}, before the web server and the rate-limit policy store (which it does
 * not depend on directly, see the constructor), and the initial route load follows the context refresh. The initial loads then contain every change up to the baseline,
 * and every later change has a higher version, which the event or the version poll applies. (Reading the baseline
 * after the initial loads, as the first poll used to, could count a change made in between as already applied.)
 * If Redis cannot be read at startup, startup goes on without a baseline after at most two {@code redis-timeout}s,
 * and the first successful version read later reloads all configuration, since changes may have been missed.
 */
@Component
@EnableConfigurationProperties(ConfigEventsProperties.class)
public class ConfigChangeListener implements SmartLifecycle {

    static final long UNKNOWN_VERSION = -1;

    /**
     * Lifecycle phase: before the web server ({@code DEFAULT_PHASE - 2048}) and every configuration store
     * ({@code DEFAULT_PHASE}), after the Redis connection factory (phase 0).
     */
    public static final int PHASE = SmartLifecycle.DEFAULT_PHASE - 4096;

    /** Outcome of the version-baseline read during startup. */
    public enum StartupBaseline {
        /** {@link #start()} has not read the baseline yet. */
        PENDING,
        /** The baseline was read before the initial configuration loads. */
        ESTABLISHED,
        /** Redis could not be read at startup; the first successful read reloads all configuration. */
        UNAVAILABLE
    }

    private static final Logger log = LoggerFactory.getLogger(ConfigChangeListener.class);

    private final ReactiveStringRedisTemplate redis;
    private final JsonMapper json;
    private final ConfigEventsProperties properties;
    private final CredentialCache credentials;
    private final AccessGrantCache grants;
    private final RouteRefreshScheduler routes;
    private final RateLimitPolicyStore rateLimits;

    private final AtomicLong lastSeenVersion = new AtomicLong(UNKNOWN_VERSION);
    private final AtomicBoolean subscribedBefore = new AtomicBoolean();
    private final AtomicBoolean pollFailing = new AtomicBoolean();
    private final AtomicBoolean subscriptionActive = new AtomicBoolean();
    private final Map<ConfigChangeType, AtomicLong> appliedEvents = new EnumMap<>(ConfigChangeType.class);
    private final AtomicLong malformedEvents = new AtomicLong();
    private final AtomicLong failedEvents = new AtomicLong();
    private final AtomicLong resyncs = new AtomicLong();
    private final AtomicReference<StartupBaseline> startupBaseline = new AtomicReference<>(StartupBaseline.PENDING);
    /** Set when the startup read failed: the first successful version read must reload everything. */
    private final AtomicBoolean resyncOnFirstVersion = new AtomicBoolean();
    private volatile Disposable.Composite running;

    /**
     * The route scheduler and the policy store are injected {@link Lazy @Lazy}: both are lifecycle beans, and Spring
     * starts a lifecycle bean's dependencies before the bean itself whatever their phases. As plain dependencies
     * they would start (and the policy store would run its initial load) before this listener had read the
     * baseline. They are only called after startup, when a change has to be applied.
     */
    public ConfigChangeListener(ReactiveStringRedisTemplate redis, JsonMapper json, ConfigEventsProperties properties,
                                CredentialCache credentials, AccessGrantCache grants,
                                @Lazy RouteRefreshScheduler routes, @Lazy RateLimitPolicyStore rateLimits) {
        this.redis = redis;
        this.json = json;
        this.properties = properties;
        this.credentials = credentials;
        this.grants = grants;
        this.routes = routes;
        this.rateLimits = rateLimits;
        for (ConfigChangeType type : ConfigChangeType.values()) {
            appliedEvents.put(type, new AtomicLong());
        }
    }

    @Override
    public void start() {
        Disposable.Composite tasks = Disposables.composite();
        // Completes when the subscription is active or its first attempt failed; polling starts after that.
        Sinks.Empty<Void> firstAttempt = Sinks.empty();
        if (properties.subscribe()) {
            tasks.add(subscription(firstAttempt).subscribe(
                    message -> handleSafely(message.getMessage()),
                    failure -> log.error("Configuration event subscription stopped", failure)));
        } else {
            firstAttempt.tryEmitEmpty();
        }
        Mono<Void> subscribedFirst = firstAttempt.asMono().timeout(properties.redisTimeout(), Mono.empty());
        // Before returning, and so before the initial route and rate-limit policy loads (see the class comment).
        establishStartupBaseline(subscribedFirst);
        tasks.add(Flux.interval(properties.versionPollInterval(), properties.versionPollInterval())
                .onBackpressureDrop()
                .concatMap(tick -> pollVersion(), 1)
                .subscribe(ignored -> { }, failure -> log.error("Configuration version polling stopped", failure)));
        running = tasks;
        log.info("Following configuration changes: Redis events {}, version poll every {}",
                properties.subscribe() ? "enabled" : "disabled", properties.versionPollInterval());
    }

    @Override
    public int getPhase() {
        return PHASE;
    }

    /**
     * Reads the version counter once the subscription's first attempt has finished, waiting at most two
     * {@code redis-timeout}s in all. Called on the startup thread, never on an event-loop thread.
     */
    void establishStartupBaseline(Mono<Void> subscribedFirst) {
        Duration limit = properties.redisTimeout().multipliedBy(2).plusMillis(500);
        Long version;
        String failure = null;
        try {
            version = subscribedFirst.then(readVersion()).block(limit);
        } catch (RuntimeException ex) {
            version = null;
            failure = ex.getClass().getSimpleName();
        }
        if (version != null) {
            // An event may already have arrived through the new subscription; keep the higher of the two.
            lastSeenVersion.accumulateAndGet(version, Math::max);
            startupBaseline.set(StartupBaseline.ESTABLISHED);
            log.info("Configuration version baseline {} read before loading configuration", version);
        } else {
            resyncOnFirstVersion.set(true);
            pollFailing.set(true);
            startupBaseline.set(StartupBaseline.UNAVAILABLE);
            log.warn("Configuration version could not be read at startup ({}); starting without a baseline, and "
                    + "all configuration is reloaded when it can be read", failure == null ? "no value" : failure);
        }
    }

    private Flux<? extends ReactiveSubscription.Message<String, String>> subscription(Sinks.Empty<Void> firstAttempt) {
        return Mono.defer(() -> redis.listenToChannelLater(ConfigChangeEvent.CHANNEL))
                .flatMapMany(messages -> {
                    onSubscribed();
                    firstAttempt.tryEmitEmpty();
                    return messages;
                })
                .retryWhen(Retry.backoff(Long.MAX_VALUE, Duration.ofSeconds(1))
                        .maxBackoff(Duration.ofSeconds(30))
                        .doBeforeRetry(signal -> {
                            subscriptionActive.set(false);
                            firstAttempt.tryEmitEmpty();
                            log.warn("Configuration event subscription to Redis failed ({}); retrying. Missed "
                                    + "changes are detected by the version poll or expire with the cache TTL",
                                    signal.failure().getClass().getSimpleName());
                        }));
    }

    private void onSubscribed() {
        subscriptionActive.set(true);
        if (subscribedBefore.getAndSet(true)) {
            // Events published while the subscription was down are lost.
            resetAll("the configuration event subscription was re-established");
        } else {
            log.info("Subscribed to configuration events on {}", ConfigChangeEvent.CHANNEL);
        }
    }

    // ----- Events -----

    /**
     * An exception escaping the subscriber would cancel the subscription for good (the retry sits upstream), so an
     * unexpected failure while applying one event is logged and answered by clearing everything instead.
     */
    void handleSafely(String message) {
        try {
            handle(message);
        } catch (RuntimeException ex) {
            failedEvents.incrementAndGet();
            log.error("Failed to apply a configuration change event", ex);
            try {
                resetAll("a configuration change event could not be applied");
            } catch (RuntimeException resetFailure) {
                log.error("Failed to clear caches after a configuration change event", resetFailure);
            }
        }
    }

    void handle(String message) {
        JsonNode event;
        try {
            event = json.readTree(message);
        } catch (RuntimeException ex) {
            malformedEvents.incrementAndGet();
            log.warn("Ignoring a malformed configuration change message ({})", ex.getClass().getSimpleName());
            return;
        }
        ConfigChangeType type = typeOf(event);
        if (type == null) {
            malformedEvents.incrementAndGet();
            log.warn("Ignoring a configuration change message of unknown type");
            return;
        }
        UUID clientId = uuid(event, "clientId");
        UUID serviceId = uuid(event, "serviceId");
        switch (type) {
            case API_KEY_REVOKED -> {
                UUID apiKeyId = uuid(event, "apiKeyId");
                String keyHash = text(event, "apiKeyHash");
                if (apiKeyId == null && keyHash == null) {
                    credentials.evictAll();
                } else {
                    credentials.evictKey(keyHash, apiKeyId);
                }
                log.info("API key revoked; evicted from the credential cache: apiKeyId={}", apiKeyId);
            }
            case CLIENT_CHANGED -> {
                credentials.evictClient(clientId);
                grants.evictClient(clientId);
                log.info("Client changed; evicted its keys and grants: clientId={}", clientId == null ? "all" : clientId);
            }
            case ACCESS_CHANGED -> {
                grants.evictClient(clientId);
                log.info("Access grants changed; evicted grants: clientId={} serviceId={}",
                        clientId == null ? "all" : clientId, serviceId);
            }
            case ROUTES_CHANGED -> {
                grants.evictAll();
                routes.refreshNow();
                log.info("Backend services changed; reloading routes: serviceId={}", serviceId);
            }
            case RATE_LIMITS_CHANGED -> {
                rateLimits.refresh();
                log.info("Rate-limit policies changed; reloading them: clientId={} serviceId={}",
                        clientId == null ? "any" : clientId, serviceId == null ? "any" : serviceId);
            }
        }
        appliedEvents.get(type).incrementAndGet();
        trackEventVersion(event.path("version").asLong(UNKNOWN_VERSION));
    }

    private void trackEventVersion(long version) {
        if (version <= 0) {
            return;
        }
        long seen = lastSeenVersion.get();
        if (seen != UNKNOWN_VERSION && version > seen + 1) {
            resetAll("configuration version jumped from " + seen + " to " + version);
        }
        lastSeenVersion.accumulateAndGet(version, Math::max);
    }

    // ----- Version poll -----

    /** The version counter; 0 when it does not exist yet. */
    private Mono<Long> readVersion() {
        return redis.opsForValue().get(ConfigChangeEvent.VERSION_KEY)
                .timeout(properties.redisTimeout())
                .map(Long::parseLong)
                .defaultIfEmpty(0L);
    }

    Mono<Void> pollVersion() {
        long seenBefore = lastSeenVersion.get();
        return readVersion()
                .doOnNext(ignored -> {
                    if (pollFailing.compareAndSet(true, false)) {
                        log.info("Configuration version can be read from Redis again");
                    }
                })
                .flatMap(current -> checkVersion(seenBefore, current))
                .onErrorResume(failure -> {
                    if (pollFailing.compareAndSet(false, true)) {
                        log.warn("Configuration version cannot be read from Redis ({}); cached credentials expire "
                                + "after their TTL meanwhile", failure.getClass().getSimpleName());
                    }
                    return Mono.empty();
                });
    }

    private Mono<Void> checkVersion(long seenBefore, long current) {
        if (resyncOnFirstVersion.compareAndSet(true, false)) {
            lastSeenVersion.accumulateAndGet(current, Math::max);
            resetAll("the configuration version could not be read at startup and is readable now (version "
                    + current + "); changes made since startup may have been missed");
            return Mono.empty();
        }
        if (seenBefore == UNKNOWN_VERSION) {
            if (lastSeenVersion.compareAndSet(UNKNOWN_VERSION, current)) {
                log.debug("Configuration version baseline: {}", current);
            }
            return Mono.empty();
        }
        if (current < seenBefore) {
            lastSeenVersion.set(current);
            resetAll("the configuration version went back from " + seenBefore + " to " + current
                    + " (Redis data was lost)");
            return Mono.empty();
        }
        if (current == seenBefore || current <= lastSeenVersion.get()) {
            return Mono.empty();
        }
        // The counter is incremented just before the event is published: give the event time to arrive.
        return Mono.delay(properties.missedEventGrace())
                .doOnNext(ignored -> {
                    long seen = lastSeenVersion.get();
                    if (seen < current) {
                        resetAll("configuration version " + current + " was reached without its event (last seen "
                                + seen + ")");
                        lastSeenVersion.accumulateAndGet(current, Math::max);
                    }
                })
                .then();
    }

    private void resetAll(String reason) {
        resyncs.incrementAndGet();
        log.info("Clearing credential and access caches, reloading routes and rate-limit policies: {}", reason);
        credentials.evictAll();
        grants.evictAll();
        routes.refreshNow();
        rateLimits.refresh();
    }

    // ----- Metrics (read by the observability configuration) -----

    /** Events of this type applied so far. */
    public long appliedEvents(ConfigChangeType type) {
        return appliedEvents.get(type).get();
    }

    /** Messages ignored because they were not valid events. */
    public long malformedEvents() {
        return malformedEvents.get();
    }

    /** Events whose application failed (answered by clearing all caches). */
    public long failedEvents() {
        return failedEvents.get();
    }

    /** Times all caches were cleared and configuration reloaded because a change may have been missed. */
    public long resyncs() {
        return resyncs.get();
    }

    /** Whether the Redis event subscription is currently established. */
    public boolean subscriptionActive() {
        return subscriptionActive.get();
    }

    /** Whether the last version poll failed. */
    public boolean versionPollFailing() {
        return pollFailing.get();
    }

    /** Outcome of the startup baseline read; {@link StartupBaseline#PENDING} until {@link #start()} has run. */
    public StartupBaseline startupBaseline() {
        return startupBaseline.get();
    }

    /** Last configuration version this instance has caught up with; for tests and diagnostics. */
    public long lastSeenVersion() {
        return lastSeenVersion.get();
    }

    // ----- JSON helpers (lenient: a missing or invalid field is treated as absent) -----

    private static ConfigChangeType typeOf(JsonNode event) {
        String type = text(event, "type");
        if (type == null) {
            return null;
        }
        try {
            return ConfigChangeType.valueOf(type);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static String text(JsonNode event, String field) {
        JsonNode value = event.get(field);
        return value != null && value.isString() ? value.asString() : null;
    }

    private static UUID uuid(JsonNode event, String field) {
        String value = text(event, field);
        if (value == null) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    @Override
    public void stop() {
        Disposable.Composite tasks = running;
        if (tasks != null) {
            tasks.dispose();
            running = null;
        }
    }

    @Override
    public boolean isRunning() {
        return running != null;
    }
}
