package com.richasingh.apigateway.gateway.logging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.richasingh.apigateway.common.model.RequestOutcome;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class RequestLogBufferTest {

    static RequestLogEntry entry(int latency) {
        return new RequestLogEntry(Uuid7.next(), UUID.randomUUID(), null, null, null, null, "GET", "/x", 200,
                RequestOutcome.SUCCESS, latency, false, null, "gateway-1", Instant.now());
    }

    @Test
    void drainsOldestFirstInBatchesOfAtMostTheRequestedSize() {
        RequestLogBuffer buffer = new RequestLogBuffer(10);
        for (int i = 0; i < 5; i++) {
            buffer.offer(entry(i));
        }

        assertThat(buffer.drain(3)).extracting(RequestLogEntry::latencyMs).containsExactly(0, 1, 2);
        assertThat(buffer.drain(3)).extracting(RequestLogEntry::latencyMs).containsExactly(3, 4);
        assertThat(buffer.drain(3)).isEmpty();
        assertThat(buffer.size()).isZero();
    }

    @Test
    void whenFullTheOldestRecordIsDroppedAndCounted() {
        RequestLogBuffer buffer = new RequestLogBuffer(3);
        for (int i = 0; i < 5; i++) {
            assertThat(buffer.offer(entry(i))).isLessThanOrEqualTo(3);
        }

        assertThat(buffer.size()).isEqualTo(3);
        assertThat(buffer.accepted()).isEqualTo(5);
        assertThat(buffer.dropped()).isEqualTo(2);
        assertThat(buffer.drain(10)).extracting(RequestLogEntry::latencyMs).containsExactly(2, 3, 4);
    }

    @Test
    void capacityMustBePositive() {
        assertThatIllegalArgumentException().isThrownBy(() -> new RequestLogBuffer(0));
    }

    @Test
    void concurrentProducersAndAConsumerLoseNothingButTheCountedDropsAndStayBounded() throws Exception {
        int capacity = 1_000;
        int producers = 8;
        int perProducer = 20_000;
        RequestLogBuffer buffer = new RequestLogBuffer(capacity);
        ConcurrentLinkedQueue<RequestLogEntry> drained = new ConcurrentLinkedQueue<>();
        AtomicBoolean producing = new AtomicBoolean(true);
        List<Integer> sizes = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(producers + 1);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
            for (int p = 0; p < producers; p++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < perProducer; i++) {
                        int size = buffer.offer(entry(i));
                        // Never more than capacity plus one record per concurrently offering thread.
                        if (size > capacity + producers) {
                            synchronized (sizes) {
                                sizes.add(size);
                            }
                        }
                    }
                    return null;
                }));
            }
            java.util.concurrent.Future<?> consumer = pool.submit(() -> {
                start.await();
                while (producing.get() || buffer.size() > 0) {
                    drained.addAll(buffer.drain(100));
                }
                return null;
            });
            start.countDown();
            for (java.util.concurrent.Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
            producing.set(false);
            consumer.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        long offered = (long) producers * perProducer;
        assertThat(sizes).isEmpty();
        assertThat(buffer.accepted()).isEqualTo(offered);
        // Every offered record was either drained exactly once or counted as dropped.
        assertThat(drained.size() + buffer.dropped()).isEqualTo(offered);
        assertThat(drained.stream().map(RequestLogEntry::logId).distinct().count()).isEqualTo(drained.size());
        assertThat(buffer.size()).isZero();
    }
}
