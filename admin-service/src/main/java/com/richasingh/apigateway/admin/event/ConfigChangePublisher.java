package com.richasingh.apigateway.admin.event;

import com.richasingh.apigateway.common.event.ConfigChangeEvent;
import java.time.Clock;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import tools.jackson.databind.json.JsonMapper;

/**
 * Announces committed configuration changes to the gateways through Redis (architecture section 7.3, layers 1 and 2).
 *
 * <ol>
 *   <li>{@code INCR apigw:config:version}: gateways poll this counter, so a missed message is still noticed.</li>
 *   <li>{@code PUBLISH apigw:config-events} with a {@link ConfigChangeEvent} carrying the new version.</li>
 * </ol>
 *
 * <p>Runs only after the database transaction has committed ({@link TransactionPhase#AFTER_COMMIT}). A Redis
 * failure at this point cannot undo the committed change, so it is logged and the request still succeeds; gateways
 * then converge through the cache TTL (bounded staleness, documented as a known limitation). The message never
 * contains an API key.
 */
@Component
public class ConfigChangePublisher {

    private static final Logger log = LoggerFactory.getLogger(ConfigChangePublisher.class);

    private final StringRedisTemplate redis;
    private final JsonMapper json;
    private final Clock clock;
    private final AtomicLong published = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();

    public ConfigChangePublisher(StringRedisTemplate redis, JsonMapper json, Clock clock) {
        this.redis = redis;
        this.json = json;
        this.clock = clock;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void publish(ConfigChange change) {
        try {
            Long version = redis.opsForValue().increment(ConfigChangeEvent.VERSION_KEY);
            ConfigChangeEvent event = new ConfigChangeEvent(change.type(), version == null ? 0L : version,
                    change.clientId(), change.serviceId(), change.apiKeyId(), change.apiKeyHash(), clock.instant());
            redis.convertAndSend(ConfigChangeEvent.CHANNEL, json.writeValueAsString(event));
            published.incrementAndGet();
        } catch (RuntimeException ex) {
            failed.incrementAndGet();
            log.warn("Configuration change {} was committed but could not be announced to gateways ({}); "
                    + "they will pick it up when their caches expire", change.type(), ex.getClass().getSimpleName());
        }
    }

    /** Changes announced successfully since startup ({@code admin.config_events{result="published"}}). */
    public long published() {
        return published.get();
    }

    /** Committed changes whose announcement failed ({@code admin.config_events{result="failed"}}). */
    public long failed() {
        return failed.get();
    }
}
