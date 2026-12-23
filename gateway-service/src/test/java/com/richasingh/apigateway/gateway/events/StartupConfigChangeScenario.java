package com.richasingh.apigateway.gateway.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.richasingh.apigateway.common.event.ConfigChangeEvent;
import com.richasingh.apigateway.common.event.ConfigChangeType;
import com.richasingh.apigateway.gateway.events.ConfigChangeListener.StartupBaseline;
import com.richasingh.apigateway.gateway.ratelimit.RateLimitPolicyRecord;
import com.richasingh.apigateway.gateway.ratelimit.RateLimitPolicyRepository;
import com.richasingh.apigateway.gateway.routing.BackendServiceDefinition;
import com.richasingh.apigateway.gateway.routing.BackendServiceDefinitionRepository;
import com.richasingh.apigateway.gateway.routing.GatewayIntegrationTestSupport;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.json.JsonMapper;

/**
 * Regression scenario for the configuration-version startup race (architecture section 7.3): a configuration
 * change is committed by "admin-service" <b>after</b> the gateway's initial rate-limit policy and route loads have
 * read the database and <b>before</b> the instance becomes ready, which is exactly where a version baseline read
 * after the initial loads used to count the change as already applied. The gateway must apply the change through
 * its event or version-poll mechanism; the periodic route and policy reloads are set to one hour here, so they
 * cannot be what applies it.
 *
 * <p>The moment is fixed by the code, not by timing: the two repositories are replaced (through a
 * {@link BeanPostProcessor}) by subclasses that record the listener's baseline when the first query of each runs,
 * and the first route query holds its result until the first policy query has finished and the change has been
 * committed and announced. Readiness needs that route result, so the change always falls between the initial loads
 * and readiness. Concrete subclasses choose the announcement: an event, or only the version counter (events off).
 */
abstract class StartupConfigChangeScenario extends GatewayIntegrationTestSupport {

    static final String ROUTE_ID = "startup-race";

    @Autowired
    ConfigChangeListener listener;

    /** What the replaced repositories saw during startup; one instance per concrete test class. */
    static final class Recorder {

        final boolean publishEvents;
        final AtomicBoolean firstRouteRead = new AtomicBoolean();
        final AtomicBoolean firstPolicyRead = new AtomicBoolean();
        final CompletableFuture<Void> initialPolicyReadDone = new CompletableFuture<>();
        /** Completes with the version counter after the change, once it is committed and announced. */
        final CompletableFuture<Long> changeAnnounced = new CompletableFuture<>();
        volatile StartupBaseline baselineAtFirstRouteRead;
        volatile StartupBaseline baselineAtFirstPolicyRead;
        volatile long versionAtFirstRouteRead;
        volatile long versionAtFirstPolicyRead;
        volatile long versionBeforeChange;
        volatile UUID raceClientId;
        volatile IssuedKey raceKey;
        volatile UUID policyId;

        Recorder(boolean publishEvents) {
            this.publishEvents = publishEvents;
        }

        /** Commits the change as admin-service would, then announces it ({@code INCR}, and the event if enabled). */
        void commitAndAnnounceChange(BeanFactory beans) {
            try {
                ReactiveStringRedisTemplate redis = beans.getBean(ReactiveStringRedisTemplate.class);
                JsonMapper json = beans.getBean(JsonMapper.class);
                String before = redis.opsForValue().get(ConfigChangeEvent.VERSION_KEY).block(Duration.ofSeconds(5));
                versionBeforeChange = before == null ? 0 : Long.parseLong(before);

                // A new backend service (new id) and a client limited to one request per hour.
                writeRoutes(route(ROUTE_ID, "/api/" + ROUTE_ID, STUB.baseUrl()).strip(2));
                raceClientId = insertClient(ROUTE_ID);
                raceKey = issueKey(raceClientId);
                grant(raceClientId, ROUTE_ID);
                policyId = insertPolicy(raceClientId, null, 1, 1, 3600);

                long version = announce(redis, json, ConfigChangeType.ROUTES_CHANGED);
                version = announce(redis, json, ConfigChangeType.RATE_LIMITS_CHANGED);
                changeAnnounced.complete(version);
            } catch (RuntimeException | Error ex) {
                changeAnnounced.completeExceptionally(ex);
                throw ex;
            }
        }

        private long announce(ReactiveStringRedisTemplate redis, JsonMapper json, ConfigChangeType type) {
            long version = redis.opsForValue().increment(ConfigChangeEvent.VERSION_KEY).block(Duration.ofSeconds(5));
            if (publishEvents) {
                ConfigChangeEvent event = new ConfigChangeEvent(type, version, null, null, null, null, Instant.now());
                redis.convertAndSend(ConfigChangeEvent.CHANNEL, json.writeValueAsString(event))
                        .block(Duration.ofSeconds(5));
            }
            return version;
        }
    }

    /** Replaces both configuration repositories by recording subclasses (production code is unchanged). */
    static BeanPostProcessor recordingRepositories(Recorder recorder, BeanFactory beans) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof BackendServiceDefinitionRepository && !(bean instanceof RecordingRoutes)) {
                    return new RecordingRoutes(recorder, beans);
                }
                if (bean instanceof RateLimitPolicyRepository && !(bean instanceof RecordingPolicies)) {
                    return new RecordingPolicies(recorder, beans);
                }
                return bean;
            }
        };
    }

    static final class RecordingRoutes extends BackendServiceDefinitionRepository {

        private final Recorder recorder;
        private final BeanFactory beans;

        RecordingRoutes(Recorder recorder, BeanFactory beans) {
            super(beans.getBean(DatabaseClient.class));
            this.recorder = recorder;
            this.beans = beans;
        }

        @Override
        public Flux<BackendServiceDefinition> findAllEnabled() {
            return Flux.defer(() -> {
                if (!recorder.firstRouteRead.compareAndSet(false, true)) {
                    return super.findAllEnabled();
                }
                ConfigChangeListener listener = beans.getBean(ConfigChangeListener.class);
                recorder.baselineAtFirstRouteRead = listener.startupBaseline();
                recorder.versionAtFirstRouteRead = listener.lastSeenVersion();
                return super.findAllEnabled().collectList()
                        // The initial loads have read the database; now the change is committed.
                        .flatMap(rows -> Mono.fromFuture(recorder.initialPolicyReadDone)
                                .timeout(Duration.ofSeconds(30))
                                .then(Mono.fromRunnable(() -> recorder.commitAndAnnounceChange(beans))
                                        .subscribeOn(Schedulers.boundedElastic()))
                                .thenReturn(rows))
                        .flatMapMany(Flux::fromIterable);
            });
        }
    }

    static final class RecordingPolicies extends RateLimitPolicyRepository {

        private final Recorder recorder;
        private final BeanFactory beans;

        RecordingPolicies(Recorder recorder, BeanFactory beans) {
            super(beans.getBean(DatabaseClient.class));
            this.recorder = recorder;
            this.beans = beans;
        }

        @Override
        public Flux<RateLimitPolicyRecord> findAllEnabled() {
            return Flux.defer(() -> {
                if (!recorder.firstPolicyRead.compareAndSet(false, true)) {
                    return super.findAllEnabled();
                }
                ConfigChangeListener listener = beans.getBean(ConfigChangeListener.class);
                recorder.baselineAtFirstPolicyRead = listener.startupBaseline();
                recorder.versionAtFirstPolicyRead = listener.lastSeenVersion();
                return super.findAllEnabled().collectList()
                        .doFinally(signal -> recorder.initialPolicyReadDone.complete(null))
                        .flatMapMany(Flux::fromIterable);
            });
        }
    }

    abstract Recorder recorder();

    /** The change must have been applied by this instance's event or version-poll path, as the subclass expects. */
    abstract void assertAppliedThroughTheExpectedPath();

    @AfterAll
    static void noPolicyIsLeftForOtherTests() {
        deleteAllPolicies();
    }

    @Test
    void aChangeCommittedBetweenTheInitialLoadsAndReadinessIsAppliedWithoutThePeriodicRefresh() throws Exception {
        Recorder recorder = recorder();
        long changeVersion = recorder.changeAnnounced.get(30, TimeUnit.SECONDS);

        // 1. The baseline was read before either initial load queried the database, and no later than the change.
        assertThat(recorder.baselineAtFirstPolicyRead).isEqualTo(StartupBaseline.ESTABLISHED);
        assertThat(recorder.baselineAtFirstRouteRead).isEqualTo(StartupBaseline.ESTABLISHED);
        assertThat(recorder.versionAtFirstPolicyRead).isEqualTo(recorder.versionBeforeChange);
        assertThat(recorder.versionAtFirstRouteRead).isEqualTo(recorder.versionBeforeChange);
        assertThat(changeVersion).isEqualTo(recorder.versionBeforeChange + 2);

        // 2. Ready: readiness came after the baseline and the initial loads (the change was committed before it).
        managementClient().get().uri("/actuator/health/readiness").exchange().expectStatus().isOk();

        // 3. The new route (new service id, new grant) and the new policy are applied by this instance.
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> client().get().uri("/api/" + ROUTE_ID + "/echo")
                .exchange().expectStatus().isOk());
        UUID serviceId = serviceId(ROUTE_ID);
        await().atMost(Duration.ofSeconds(15)).until(() -> rateLimitPolicies.current()
                .flatMap(policies -> policies.resolve(recorder.raceClientId, serviceId)).isPresent());
        clientWithKey(recorder.raceKey.value()).get().uri("/api/" + ROUTE_ID + "/echo").exchange()
                .expectStatus().isOk();
        clientWithKey(recorder.raceKey.value()).get().uri("/api/" + ROUTE_ID + "/echo").exchange()
                .expectStatus().isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

        // 4. Caught up with the change, through the expected mechanism.
        assertThat(listener.lastSeenVersion()).isGreaterThanOrEqualTo(changeVersion);
        assertAppliedThroughTheExpectedPath();
    }
}
