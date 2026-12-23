package com.richasingh.apigateway.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.richasingh.apigateway.common.model.RateLimitFailMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.route.Route;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

class BackendRouteLocatorTest {

    private final BackendServiceDefinitionRepository repository = mock(BackendServiceDefinitionRepository.class);
    private final BackendRouteFactory factory = mock(BackendRouteFactory.class);
    private final BackendRouteLocator locator = new BackendRouteLocator(repository, factory);

    private static BackendServiceDefinition service(String routeId, String prefix) {
        return new BackendServiceDefinition(UUID.randomUUID(), routeId, prefix, "http://" + routeId + ".internal", 0,
                2000, 5000, false, RateLimitFailMode.OPEN);
    }

    private static Route route(String id) {
        return Route.async().id(id).uri("http://" + id + ".internal").predicate(exchange -> true).build();
    }

    private List<String> routeIds() {
        return locator.getRoutes().map(Route::getId).collectList().block();
    }

    @Test
    void everyValidEnabledServiceBecomesARouteAndInvalidOnesAreSkipped() {
        BackendServiceDefinition orders = service("orders", "/api/orders");
        BackendServiceDefinition unsafe = service("unsafe", "/api/unsafe");
        when(repository.findAllEnabled()).thenReturn(Flux.just(orders, unsafe));
        when(factory.toRoute(orders)).thenReturn(Optional.of(route("orders")));
        when(factory.toRoute(unsafe)).thenReturn(Optional.empty());

        assertThat(routeIds()).containsExactly("orders");
    }

    @Test
    void aDatabaseFailureKeepsTheRoutesOfTheLastSuccessfulLoad() {
        BackendServiceDefinition orders = service("orders", "/api/orders");
        when(repository.findAllEnabled())
                .thenReturn(Flux.just(orders))
                .thenReturn(Flux.error(new IllegalStateException("connection refused")));
        when(factory.toRoute(orders)).thenReturn(Optional.of(route("orders")));

        assertThat(routeIds()).containsExactly("orders");
        assertThat(routeIds()).containsExactly("orders");
    }

    @Test
    void beforeTheFirstSuccessfulLoadAFailureMeansNoRoutes() {
        when(repository.findAllEnabled()).thenReturn(Flux.error(new IllegalStateException("down")));

        assertThat(routeIds()).isEmpty();
        verify(factory, never()).toRoute(any());
    }

    @Test
    void routesAreRebuiltOnlyWhenTheServicesChanged() {
        BackendServiceDefinition orders = service("orders", "/api/orders");
        BackendServiceDefinition users = service("users", "/api/users");
        when(repository.findAllEnabled())
                .thenReturn(Flux.just(orders))
                .thenReturn(Flux.just(orders))
                .thenReturn(Flux.just(orders, users))
                .thenReturn(Flux.empty());
        when(factory.toRoute(orders)).thenReturn(Optional.of(route("orders")));
        when(factory.toRoute(users)).thenReturn(Optional.of(route("users")));

        assertThat(routeIds()).containsExactly("orders");
        assertThat(routeIds()).containsExactly("orders");
        verify(factory, times(1)).toRoute(orders);

        assertThat(routeIds()).containsExactly("orders", "users");
        // A disabled or deleted service is no longer returned by the repository, so its route disappears.
        assertThat(routeIds()).isEmpty();
    }

    // Overlapping loads. Each query is a manually completed publisher, so the tests choose the completion order.

    private final List<Sinks.Many<BackendServiceDefinition>> queries = new ArrayList<>();
    private final List<Long> startedLoadsAtQuery = new ArrayList<>();

    private void controlledQueries() {
        when(repository.findAllEnabled()).thenAnswer(invocation -> {
            startedLoadsAtQuery.add(locator.startedLoads());
            Sinks.Many<BackendServiceDefinition> sink = Sinks.many().unicast().onBackpressureBuffer();
            queries.add(sink);
            return sink.asFlux();
        });
    }

    private CompletableFuture<List<String>> startLoad() {
        return locator.getRoutes().map(Route::getId).collectList().toFuture();
    }

    private static void complete(Sinks.Many<BackendServiceDefinition> query, BackendServiceDefinition... rows) {
        for (BackendServiceDefinition row : rows) {
            query.tryEmitNext(row);
        }
        query.tryEmitComplete();
    }

    @Test
    void eachLoadTakesItsSequenceNumberBeforeItQueriesTheDatabase() {
        controlledQueries();
        startLoad();
        startLoad();

        assertThat(startedLoadsAtQuery).containsExactly(1L, 2L);
    }

    @Test
    void anOlderLoadFinishingAfterANewerOneDoesNotReplaceItsRoutes() {
        BackendServiceDefinition orders = service("orders", "/api/orders");
        BackendServiceDefinition users = service("users", "/api/users");
        when(factory.toRoute(orders)).thenReturn(Optional.of(route("orders")));
        when(factory.toRoute(users)).thenReturn(Optional.of(route("users")));
        controlledQueries();
        CompletableFuture<List<String>> older = startLoad();
        CompletableFuture<List<String>> newer = startLoad();

        // The newer load read the state after a change and finishes first; the older one read it before.
        complete(queries.get(1), orders, users);
        assertThat(newer.join()).containsExactly("orders", "users");
        complete(queries.get(0), orders);

        // The older load returns the newer routes (the framework caches what getRoutes emits) and changes nothing.
        assertThat(older.join()).containsExactly("orders", "users");
        assertThat(locator.activeRoutes()).isEqualTo(2);
        verify(factory, times(1)).toRoute(orders);              // the stale load built no routes of its own
        when(repository.findAllEnabled()).thenReturn(Flux.just(orders, users));
        assertThat(routeIds()).containsExactly("orders", "users");
    }

    @Test
    void loadsFinishingInOrderApplyTheLastOne() {
        BackendServiceDefinition orders = service("orders", "/api/orders");
        BackendServiceDefinition users = service("users", "/api/users");
        when(factory.toRoute(orders)).thenReturn(Optional.of(route("orders")));
        when(factory.toRoute(users)).thenReturn(Optional.of(route("users")));
        controlledQueries();
        CompletableFuture<List<String>> first = startLoad();
        CompletableFuture<List<String>> second = startLoad();

        complete(queries.get(0), orders);
        complete(queries.get(1), orders, users);

        assertThat(first.join()).containsExactly("orders");
        assertThat(second.join()).containsExactly("orders", "users");
        assertThat(locator.activeRoutes()).isEqualTo(2);
    }

    @Test
    void anOlderLoadWithUnchangedRowsFinishingLastKeepsTheNewerRoutes() {
        BackendServiceDefinition orders = service("orders", "/api/orders");
        BackendServiceDefinition users = service("users", "/api/users");
        when(factory.toRoute(orders)).thenReturn(Optional.of(route("orders")));
        when(factory.toRoute(users)).thenReturn(Optional.of(route("users")));
        controlledQueries();
        startLoad();
        complete(queries.get(0), orders);                       // load 1: {orders}

        CompletableFuture<List<String>> older = startLoad();    // load 2 reads {orders} again
        CompletableFuture<List<String>> newer = startLoad();    // load 3 reads {orders, users}
        complete(queries.get(2), orders, users);
        complete(queries.get(1), orders);

        assertThat(newer.join()).containsExactly("orders", "users");
        assertThat(older.join()).containsExactly("orders", "users");
        assertThat(locator.activeRoutes()).isEqualTo(2);
    }

    @Test
    void aFailedNewerLoadKeepsTheLastGoodRoutesAndDoesNotBlockAnOlderSuccessfulLoad() {
        BackendServiceDefinition orders = service("orders", "/api/orders");
        BackendServiceDefinition users = service("users", "/api/users");
        when(factory.toRoute(orders)).thenReturn(Optional.of(route("orders")));
        when(factory.toRoute(users)).thenReturn(Optional.of(route("users")));
        controlledQueries();
        startLoad();
        complete(queries.get(0), orders);                       // last good: {orders}

        CompletableFuture<List<String>> older = startLoad();
        CompletableFuture<List<String>> newer = startLoad();
        queries.get(2).tryEmitError(new IllegalStateException("connection refused"));
        assertThat(newer.join()).containsExactly("orders");     // the failure keeps the last good routes
        assertThat(locator.failedLoads()).isEqualTo(1);

        complete(queries.get(1), orders, users);                // nothing newer was applied, so this one is
        assertThat(older.join()).containsExactly("orders", "users");
        assertThat(locator.activeRoutes()).isEqualTo(2);
    }
}
