package com.richasingh.apigateway.admin.auth;

import com.richasingh.apigateway.admin.security.AdminSecurityProperties;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.stereotype.Component;

/**
 * Caps how many BCrypt password checks run at the same time in this instance.
 *
 * <p>The cap counts permits, not threads: a request on a virtual thread that waits for a permit blocks on the
 * semaphore without using CPU, so any number of virtual threads still runs at most {@code max} checks at once.
 * A request that gets no permit within {@code permit-wait} is refused with
 * {@link LoginCapacityExceededException} (503 + Retry-After). A {@link Permit} is released exactly once, by
 * {@link Permit#close()}, which callers invoke through try-with-resources so every outcome releases it.
 */
@Component
public class PasswordCheckLimiter {

    private final Semaphore permits;
    private final int maxPermits;
    private final Duration permitWait;
    private final Duration retryAfter;

    public PasswordCheckLimiter(AdminSecurityProperties properties) {
        AdminSecurityProperties.Login login = properties.login();
        this.maxPermits = login.effectiveMaxConcurrentPasswordChecks();
        this.permits = new Semaphore(maxPermits, true);
        this.permitWait = login.permitWait();
        this.retryAfter = login.capacityRetryAfter();
    }

    /**
     * @return a permit that must be closed (use try-with-resources)
     * @throws LoginCapacityExceededException if no permit became free within the configured wait
     */
    public Permit acquire() {
        boolean acquired;
        try {
            acquired = permits.tryAcquire(permitWait.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new LoginCapacityExceededException(retryAfter);
        }
        if (!acquired) {
            throw new LoginCapacityExceededException(retryAfter);
        }
        return new Permit();
    }

    /** Permits currently free (for monitoring and tests). */
    public int availablePermits() {
        return permits.availablePermits();
    }

    /** The configured maximum number of simultaneous password checks. */
    public int maxPermits() {
        return maxPermits;
    }

    /** One password-check slot. Closing it more than once has no further effect. */
    public final class Permit implements AutoCloseable {

        private final AtomicBoolean released = new AtomicBoolean();

        private Permit() {
        }

        @Override
        public void close() {
            if (released.compareAndSet(false, true)) {
                permits.release();
            }
        }
    }
}
