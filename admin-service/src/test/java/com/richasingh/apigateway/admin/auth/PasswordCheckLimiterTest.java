package com.richasingh.apigateway.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.richasingh.apigateway.admin.support.TestSecurityProperties;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class PasswordCheckLimiterTest {

    private static PasswordCheckLimiter limiter(int permits, Duration wait) {
        return new PasswordCheckLimiter(TestSecurityProperties.defaults().passwordChecks(permits, wait)
                .capacityRetryAfter(Duration.ofSeconds(2)).build());
    }

    @Test
    void refusesWhenAllPermitsAreHeldAndRecoversWhenOneIsReleased() {
        PasswordCheckLimiter limiter = limiter(2, Duration.ZERO);
        PasswordCheckLimiter.Permit first = limiter.acquire();
        PasswordCheckLimiter.Permit second = limiter.acquire();

        assertThatThrownBy(limiter::acquire)
                .isInstanceOfSatisfying(LoginCapacityExceededException.class,
                        ex -> assertThat(ex.getRetryAfterSeconds()).isEqualTo(2));

        first.close();
        try (PasswordCheckLimiter.Permit third = limiter.acquire()) {
            assertThat(limiter.availablePermits()).isZero();
        }
        second.close();
        assertThat(limiter.availablePermits()).isEqualTo(2);
    }

    @Test
    void closingAPermitTwiceReleasesItOnlyOnce() {
        PasswordCheckLimiter limiter = limiter(1, Duration.ZERO);
        PasswordCheckLimiter.Permit permit = limiter.acquire();

        permit.close();
        permit.close();

        assertThat(limiter.availablePermits()).isEqualTo(1);
    }

    @Test
    void tryWithResourcesReleasesThePermitWhenTheBodyThrows() {
        PasswordCheckLimiter limiter = limiter(1, Duration.ZERO);
        for (int i = 0; i < 10; i++) {
            assertThatThrownBy(() -> {
                try (PasswordCheckLimiter.Permit permit = limiter.acquire()) {
                    throw new IllegalStateException("failure inside the check");
                }
            }).isInstanceOf(IllegalStateException.class);
            assertThat(limiter.availablePermits()).isEqualTo(1);
        }
    }

    @Test
    void waitsUpToTheConfiguredTimeForAPermit() throws Exception {
        PasswordCheckLimiter limiter = limiter(1, Duration.ofSeconds(5));
        PasswordCheckLimiter.Permit held = limiter.acquire();
        CountDownLatch waiting = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Boolean> waiter = executor.submit(() -> {
                waiting.countDown();
                try (PasswordCheckLimiter.Permit permit = limiter.acquire()) {
                    return true;
                }
            });
            waiting.await();
            Thread.sleep(100);
            held.close();
            assertThat(waiter.get(5, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(limiter.availablePermits()).isEqualTo(1);
    }

    @Test
    void manyVirtualThreadsNeverRunMoreChecksThanThePermitCount() throws Exception {
        int permits = 3;
        PasswordCheckLimiter limiter = limiter(permits, Duration.ofSeconds(10));
        AtomicInteger running = new AtomicInteger();
        AtomicInteger maxRunning = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 200; i++) {
                futures.add(executor.submit(() -> {
                    try (PasswordCheckLimiter.Permit permit = limiter.acquire()) {
                        int now = running.incrementAndGet();
                        maxRunning.accumulateAndGet(now, Math::max);
                        Thread.sleep(2);
                        running.decrementAndGet();
                    }
                    return null;
                }));
            }
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        }

        assertThat(maxRunning.get()).isBetween(1, permits);
        assertThat(limiter.availablePermits()).isEqualTo(permits);
    }

    @Test
    void interruptedWaitIsRefusedAndKeepsTheInterruptFlag() {
        PasswordCheckLimiter limiter = limiter(1, Duration.ofSeconds(5));
        PasswordCheckLimiter.Permit held = limiter.acquire();
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(limiter::acquire).isInstanceOf(LoginCapacityExceededException.class);
            assertThat(Thread.interrupted()).isTrue();
        } finally {
            held.close();
        }
        assertThat(limiter.availablePermits()).isEqualTo(1);
    }

    @Test
    void zeroMeansOnePermitPerCpuCore() {
        PasswordCheckLimiter limiter = new PasswordCheckLimiter(TestSecurityProperties.defaults()
                .passwordChecks(0, Duration.ZERO).build());

        assertThat(limiter.maxPermits()).isEqualTo(Runtime.getRuntime().availableProcessors());
    }
}
