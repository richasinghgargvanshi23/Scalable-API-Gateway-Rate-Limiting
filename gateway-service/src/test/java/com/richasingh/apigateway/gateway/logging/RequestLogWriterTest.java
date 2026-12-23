package com.richasingh.apigateway.gateway.logging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.r2dbc.spi.R2dbcDataIntegrityViolationException;
import io.r2dbc.spi.R2dbcNonTransientResourceException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/** The writer with a mocked repository: batching, retries, duplicates, overflow, bad rows and shutdown. */
class RequestLogWriterTest {

    private final RequestLogRepository repository = mock(RequestLogRepository.class);
    private final List<List<UUID>> attempts = Collections.synchronizedList(new ArrayList<>());
    private RequestLogBuffer buffer;
    private RequestLogWriter writer;

    private void writer(int capacity, int batch, Duration flush, Duration initialBackoff, Duration maxBackoff,
            Duration shutdown) {
        RequestLogProperties properties = new RequestLogProperties(true, "gw-test", capacity, batch, flush,
                Duration.ofSeconds(2), initialBackoff, maxBackoff, shutdown);
        buffer = new RequestLogBuffer(capacity);
        writer = new RequestLogWriter(repository, buffer, properties);
    }

    private void standardWriter() {
        writer(100, 5, Duration.ofMillis(50), Duration.ofMillis(20), Duration.ofMillis(50), Duration.ofSeconds(2));
    }

    @AfterEach
    void stopWriter() {
        if (writer != null) {
            writer.stop();
        }
    }

    /** Records every attempt (its log ids) and answers with the given results, the last one repeatedly. */
    @SafeVarargs
    private void repositoryAnswers(Mono<Long>... results) {
        AtomicInteger call = new AtomicInteger();
        when(repository.insertAll(anyList())).thenAnswer(invocation -> {
            List<RequestLogEntry> batch = invocation.getArgument(0);
            attempts.add(batch.stream().map(RequestLogEntry::logId).toList());
            return results[Math.min(call.getAndIncrement(), results.length - 1)];
        });
    }

    private List<RequestLogEntry> offer(int count) {
        List<RequestLogEntry> entries = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            RequestLogEntry entry = RequestLogBufferTest.entry(i);
            entries.add(entry);
            writer.recordBuffered(buffer.offer(entry));
        }
        return entries;
    }

    private static Mono<Long> connectionFailure() {
        return Mono.error(new R2dbcNonTransientResourceException("connection refused"));
    }

    @Test
    void writesInBatchesOfTheConfiguredSize() {
        standardWriter();
        AtomicInteger rows = new AtomicInteger();
        when(repository.insertAll(anyList())).thenAnswer(invocation -> {
            List<RequestLogEntry> batch = invocation.getArgument(0);
            attempts.add(batch.stream().map(RequestLogEntry::logId).toList());
            rows.addAndGet(batch.size());
            return Mono.just((long) batch.size());
        });
        writer.start();

        offer(12);

        await().atMost(Duration.ofSeconds(5)).until(() -> writer.written() == 12);
        assertThat(attempts).allSatisfy(batch -> assertThat(batch).hasSizeLessThanOrEqualTo(5));
        assertThat(attempts.stream().flatMap(List::stream).distinct()).hasSize(12);
        assertThat(writer.duplicatesSkipped()).isZero();
        assertThat(buffer.size()).isZero();
    }

    @Test
    void aFailedBatchIsRetriedWithExactlyTheSameLogIds() {
        standardWriter();
        repositoryAnswers(connectionFailure(), connectionFailure(), Mono.just(5L));
        writer.start();

        List<RequestLogEntry> entries = offer(5);

        await().atMost(Duration.ofSeconds(5)).until(() -> writer.written() == 5);
        List<UUID> ids = entries.stream().map(RequestLogEntry::logId).toList();
        assertThat(attempts).hasSize(3).allSatisfy(attempt -> assertThat(attempt).isEqualTo(ids));
        assertThat(writer.failedAttempts()).isEqualTo(2);
        assertThat(writer.duplicatesSkipped()).isZero();
        assertThat(writer.inFlight()).isZero();
    }

    @Test
    void aBatchCommittedDespiteAFailureIsSkippedOnRetryNotDuplicated() {
        standardWriter();
        // The first attempt fails after the commit (acknowledgement lost); the retry finds every log_id stored.
        repositoryAnswers(Mono.error(new R2dbcNonTransientResourceException("connection reset")), Mono.just(0L));
        writer.start();

        offer(5);

        await().atMost(Duration.ofSeconds(5)).until(() -> writer.duplicatesSkipped() == 5);
        assertThat(writer.written()).isZero();
        assertThat(attempts).hasSize(2);
        assertThat(attempts.get(1)).isEqualTo(attempts.get(0));
    }

    @Test
    void duringAnOutageMemoryStaysBoundedAndTheOldestRecordsAreDroppedAndCounted() {
        writer(10, 5, Duration.ofMillis(20), Duration.ofMillis(20), Duration.ofMillis(50), Duration.ofMillis(200));
        repositoryAnswers(connectionFailure());
        writer.start();

        offer(5);
        await().atMost(Duration.ofSeconds(5)).until(() -> writer.inFlight() == 5);
        offer(25);

        assertThat(writer.inFlight()).isEqualTo(5);
        assertThat(buffer.size()).isEqualTo(10);
        assertThat(buffer.dropped()).isEqualTo(15);
        assertThat(writer.inFlight() + buffer.size() + buffer.dropped()).isEqualTo(30);
    }

    @Test
    void retriesBackOffSoAnOutageCausesNoRetryStorm() throws InterruptedException {
        writer(100, 5, Duration.ofMillis(20), Duration.ofMillis(50), Duration.ofMillis(200), Duration.ofMillis(100));
        repositoryAnswers(connectionFailure());
        writer.start();

        offer(5);
        Thread.sleep(1_500);

        // 50, 100, 200, 200, ... ms (with jitter): far fewer attempts than without backoff.
        assertThat(writer.failedAttempts()).isBetween(3L, 14L);
        assertThat(attempts.size()).isLessThanOrEqualTo(15);
    }

    @Test
    void rowsTheDatabaseRejectsAreDroppedAloneAndTheRestIsWritten() {
        standardWriter();
        List<RequestLogEntry> entries = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            entries.add(RequestLogBufferTest.entry(i));
        }
        when(repository.insertAll(anyList())).thenAnswer(invocation -> {
            List<RequestLogEntry> batch = invocation.getArgument(0);
            attempts.add(batch.stream().map(RequestLogEntry::logId).toList());
            if (batch.size() > 1) {
                return Mono.error(new R2dbcDataIntegrityViolationException("invalid input", "22P02"));
            }
            return batch.getFirst().logId().equals(entries.get(1).logId())
                    ? Mono.error(new R2dbcDataIntegrityViolationException("invalid input", "22P02"))
                    : Mono.just(1L);
        });
        writer.start();

        entries.forEach(entry -> writer.recordBuffered(buffer.offer(entry)));

        await().atMost(Duration.ofSeconds(5)).until(() -> writer.written() == 4);
        assertThat(writer.rejected()).isEqualTo(1);
        assertThat(writer.failedAttempts()).isZero();
        assertThat(writer.duplicatesSkipped()).isZero();
        // One batch attempt, then one attempt per row.
        assertThat(attempts).hasSize(6);
    }

    @Test
    void shutdownWritesWhatIsLeft() {
        writer(100, 5, Duration.ofHours(1), Duration.ofMillis(20), Duration.ofMillis(50), Duration.ofSeconds(2));
        when(repository.insertAll(anyList())).thenAnswer(invocation -> {
            List<RequestLogEntry> batch = invocation.getArgument(0);
            return Mono.just((long) batch.size());
        });
        writer.start();

        offer(3); // fewer than a batch: only the (hour-long) timer or shutdown would write them

        writer.stop();
        assertThat(writer.written()).isEqualTo(3);
        assertThat(writer.unwrittenAtShutdown()).isZero();
        assertThat(writer.isRunning()).isFalse();
    }

    @Test
    void shutdownGivesUpAfterTheTimeoutAndCountsTheLostRecords() {
        writer(100, 5, Duration.ofMillis(20), Duration.ofMillis(20), Duration.ofMillis(50), Duration.ofMillis(300));
        repositoryAnswers(connectionFailure());
        writer.start();
        offer(8);

        long start = System.nanoTime();
        writer.stop();

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
        assertThat(writer.written()).isZero();
        assertThat(writer.unwrittenAtShutdown()).isEqualTo(8);
    }

    @Test
    void dataErrorsAreRecognisedBySqlStateClass() {
        assertThat(RequestLogWriter.isDataError(new R2dbcDataIntegrityViolationException("x", "23505"))).isTrue();
        assertThat(RequestLogWriter.isDataError(new RuntimeException(
                new R2dbcDataIntegrityViolationException("x", "22021")))).isTrue();
        assertThat(RequestLogWriter.isDataError(new R2dbcNonTransientResourceException("x", "08006"))).isFalse();
        assertThat(RequestLogWriter.isDataError(new java.util.concurrent.TimeoutException())).isFalse();
    }
}
