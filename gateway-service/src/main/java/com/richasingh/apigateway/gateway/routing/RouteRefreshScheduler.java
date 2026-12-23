package com.richasingh.apigateway.gateway.routing;

import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.event.RefreshRoutesEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

/**
 * Keeps the route table current (architecture section 3.1) by asking Spring Cloud Gateway to reload routes
 * ({@link RefreshRoutesEvent}, which re-reads {@link BackendRouteLocator}):
 *
 * <ol>
 *   <li><b>On demand</b> ({@link #refreshNow()}): called by {@code ConfigChangeListener} when admin-service announces
 *       a {@code ROUTES_CHANGED} event on Redis, or when the configuration version shows a missed event.</li>
 *   <li><b>Periodically</b> ({@code gateway.routing.refresh-interval}), so a change is applied within one interval
 *       even while Redis is unavailable.</li>
 * </ol>
 *
 * <p>Neither path blocks: the timer runs on Reactor's parallel scheduler and the database read is reactive.
 */
@Component
public class RouteRefreshScheduler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(RouteRefreshScheduler.class);

    private final ApplicationEventPublisher events;
    private final GatewayRoutingProperties properties;
    private volatile Disposable running;

    public RouteRefreshScheduler(ApplicationEventPublisher events, GatewayRoutingProperties properties) {
        this.events = events;
        this.properties = properties;
    }

    /** Requests a reload of all routes now. */
    public void refreshNow() {
        events.publishEvent(new RefreshRoutesEvent(this));
    }

    @Override
    public void start() {
        Duration interval = properties.refreshInterval();
        running = Flux.interval(interval, interval)
                .subscribe(tick -> refreshNow(), failure -> log.error("Periodic route refresh stopped", failure));
        log.info("Route refresh scheduled every {}", interval);
    }

    @Override
    public void stop() {
        Disposable task = running;
        if (task != null) {
            task.dispose();
            running = null;
        }
    }

    @Override
    public boolean isRunning() {
        return running != null;
    }
}
