package com.richasingh.apigateway.gateway.routing;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Supplies the gateway's routes from the enabled rows of {@code backend_services}, read with non-blocking R2DBC.
 * Spring Cloud Gateway caches the result and serves every request from that cache; this locator is called only when
 * routes are refreshed ({@link RouteRefreshScheduler}).
 *
 * <p>If the database cannot be read, the routes of the last successful load are kept, so a database outage does not
 * take routing down; before the first successful load there are no routes (every path answers 404). Only enabled
 * rows are loaded: a disabled or deleted service stops being routed at the next refresh.
 *
 * <p>Load results are kept for the metrics ({@code gateway.routes.*}) and for readiness: an instance is ready only
 * after its first successful load ({@link #hasLoadedRoutes()}).
 *
 * <p>Loads can overlap (a refresh event can start one while another is still reading). Each load takes a sequence
 * number when it starts, before it queries the database, and its result is applied only if no load that started
 * later has been applied already. A load that finishes after a newer one returns the newer load's routes instead of
 * its own, older rows, so neither this locator nor the framework's route cache can go back to stale routes.
 */
@Component
public class BackendRouteLocator implements RouteLocator {

    private static final Logger log = LoggerFactory.getLogger(BackendRouteLocator.class);

    private final BackendServiceDefinitionRepository repository;
    private final BackendRouteFactory routeFactory;
    private final AtomicReference<Snapshot> lastGood = new AtomicReference<>(new Snapshot(0, null, List.of()));
    /** Sequence number of the last load started; the first load is 1. */
    private final AtomicLong startedLoads = new AtomicLong();
    private final AtomicLong successfulLoads = new AtomicLong();
    private final AtomicLong failedLoads = new AtomicLong();
    private final AtomicLong lastSuccessEpochMillis = new AtomicLong();

    /** {@code load}: sequence number of the load these routes come from (0: none yet). */
    private record Snapshot(long load, List<BackendServiceDefinition> definitions, List<Route> routes) {
    }

    public BackendRouteLocator(BackendServiceDefinitionRepository repository, BackendRouteFactory routeFactory) {
        this.repository = repository;
        this.routeFactory = routeFactory;
    }

    @Override
    public Flux<Route> getRoutes() {
        return Flux.defer(() -> {
            long load = startedLoads.incrementAndGet();
            return repository.findAllEnabled()
                    .collectList()
                    .map(definitions -> applyIfNewest(load, definitions))
                    .doOnNext(routes -> {
                        successfulLoads.incrementAndGet();
                        lastSuccessEpochMillis.set(System.currentTimeMillis());
                    })
                    .onErrorResume(failure -> {
                        failedLoads.incrementAndGet();
                        List<Route> kept = lastGood.get().routes();
                        log.warn("Could not load routes from the database ({}); keeping the {} route(s) of the last "
                                + "successful load", failure.getClass().getSimpleName(), kept.size());
                        return Mono.just(kept);
                    })
                    .flatMapMany(Flux::fromIterable);
        });
    }

    /** Whether routes have been loaded successfully at least once (possibly zero routes). */
    public boolean hasLoadedRoutes() {
        return lastGood.get().definitions() != null;
    }

    /** Number of routes currently served. */
    public int activeRoutes() {
        return lastGood.get().routes().size();
    }

    public long successfulLoads() {
        return successfulLoads.get();
    }

    public long failedLoads() {
        return failedLoads.get();
    }

    /** Time of the last successful load in seconds since the epoch; 0 before the first one. */
    public double lastSuccessEpochSeconds() {
        return lastSuccessEpochMillis.get() / 1000.0;
    }

    /** Number of loads started so far; for tests. */
    long startedLoads() {
        return startedLoads.get();
    }

    /**
     * Applies the rows read by load number {@code load}, unless a load that started later has been applied already;
     * returns the routes now in use either way.
     */
    private List<Route> applyIfNewest(long load, List<BackendServiceDefinition> definitions) {
        List<Route> built = null;
        while (true) {
            Snapshot previous = lastGood.get();
            if (load < previous.load()) {
                log.debug("Route load {} finished after the newer load {}; its rows are discarded", load,
                        previous.load());
                return previous.routes();
            }
            if (definitions.equals(previous.definitions())) {
                if (lastGood.compareAndSet(previous, new Snapshot(load, previous.definitions(), previous.routes()))) {
                    return previous.routes();
                }
                continue;
            }
            if (built == null) {
                built = definitions.stream()
                        .map(routeFactory::toRoute)
                        .flatMap(Optional::stream)
                        .toList();
            }
            if (lastGood.compareAndSet(previous, new Snapshot(load, List.copyOf(definitions), built))) {
                log.info("Loaded {} route(s) from {} enabled backend service(s): {}", built.size(),
                        definitions.size(), built.stream().map(Route::getId).toList());
                return built;
            }
        }
    }
}
