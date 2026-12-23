package com.richasingh.apigateway.gateway.logging;

import io.r2dbc.spi.R2dbcException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.util.retry.Retry;

/**
 * Writes buffered request-log records to {@code request_logs} in batches (architecture section 4.4).
 *
 * <ul>
 *   <li><b>Batching</b>: a batch is written when {@code batch-size} records are waiting, and at the latest every
 *       {@code flush-interval}. Only one batch is in flight at a time.</li>
 *   <li><b>Non-blocking</b>: inserts are reactive R2DBC calls; nothing here waits on a request thread. Only
 *       {@link #stop()} blocks, on the thread that shuts the application down.</li>
 *   <li><b>Retries without duplicates</b>: a failed batch is kept and retried with exponential backoff
 *       ({@code retry-initial-backoff} doubling up to {@code retry-max-backoff}), so an outage causes no retry storm.
 *       Every retry sends the same records with the same {@code log_id}s, and the insert skips ids that already
 *       exist; a batch that was committed although the acknowledgement was lost is therefore not written twice.</li>
 *   <li><b>Bad rows</b>: if the database rejects the data itself (SQLState class 22 or 23), the batch is written
 *       row by row and only the rejected rows are dropped and counted.</li>
 *   <li><b>Bounded memory</b>: while a batch is retried, new records wait in the bounded {@link RequestLogBuffer},
 *       which drops its oldest records when full. At most {@code buffer-capacity + batch-size} records are held.</li>
 *   <li><b>Shutdown</b>: after the web server has stopped, what is left is written for at most
 *       {@code shutdown-timeout}; anything still unwritten is counted and logged.</li>
 * </ul>
 *
 * <p>Delivery is <b>best effort and at most once</b>: records live only in memory until written, so a crash, a kill,
 * an overflow or a shutdown timeout loses them, and nothing is re-sent after a restart. The application log line of
 * each request remains the complete record.
 */
@Component
public class RequestLogWriter implements SmartLifecycle {

    /** Lower than the web server's lifecycles, so it stops after them: the last requests are still recorded. */
    static final int PHASE = 0;

    private static final Duration SHUTDOWN_RETRY_DELAY = Duration.ofMillis(200);
    private static final Duration DROP_REPORT_INTERVAL = Duration.ofSeconds(60);

    private static final Logger log = LoggerFactory.getLogger(RequestLogWriter.class);

    private final RequestLogRepository repository;
    private final RequestLogBuffer buffer;
    private final RequestLogProperties properties;
    private final Sinks.Many<Boolean> wakeUps = Sinks.many().multicast().directBestEffort();
    private final AtomicBoolean wakeRequested = new AtomicBoolean();
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean failing = new AtomicBoolean();

    private final AtomicLong written = new AtomicLong();
    private final AtomicLong duplicatesSkipped = new AtomicLong();
    private final AtomicLong rejected = new AtomicLong();
    private final AtomicLong failedAttempts = new AtomicLong();
    private final AtomicLong unwrittenAtShutdown = new AtomicLong();
    private final AtomicLong reportedDrops = new AtomicLong();
    private volatile long lastDropReportNanos = System.nanoTime() - DROP_REPORT_INTERVAL.toNanos();

    /** The batch being written or retried; kept until it is written so a retry re-sends exactly these records. */
    private volatile List<RequestLogEntry> pending = List.of();
    private volatile Disposable loop;

    public RequestLogWriter(RequestLogRepository repository, RequestLogBuffer buffer,
            RequestLogProperties properties) {
        this.repository = repository;
        this.buffer = buffer;
        this.properties = properties;
    }

    /** Called after a record was buffered: wakes the writer as soon as a full batch is waiting. */
    public void recordBuffered(int waiting) {
        if (waiting >= properties.batchSize() && wakeRequested.compareAndSet(false, true)) {
            wakeUps.tryEmitNext(Boolean.TRUE);
        }
    }

    @Override
    public void start() {
        if (!properties.enabled() || !running.compareAndSet(false, true)) {
            return;
        }
        Flux<Object> ticks = Flux.interval(properties.flushInterval(), properties.flushInterval()).cast(Object.class);
        loop = Flux.merge(ticks, wakeUps.asFlux())
                .onBackpressureDrop()
                .concatMap(signal -> writeAvailable()
                        .onErrorResume(failure -> {
                            log.error("Request-log writer failed unexpectedly ({}); it continues with the next batch",
                                    failure.getClass().getSimpleName());
                            return Mono.empty();
                        }), 1)
                .subscribe();
        log.info("Request-log persistence started: instance={} batchSize={} flushInterval={} bufferCapacity={}",
                properties.instanceId(), properties.batchSize(), properties.flushInterval(),
                properties.bufferCapacity());
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        Disposable current = loop;
        if (current != null) {
            // Cancels an insert that may be in flight; its records are still in `pending` and are sent again below.
            // If they had been committed, their log_ids already exist and the insert skips them.
            current.dispose();
        }
        long startNanos = System.nanoTime();
        try {
            flushAll().block(properties.shutdownTimeout());
        } catch (RuntimeException timeoutOrFailure) {
            log.warn("Request-log flush at shutdown did not finish within {} ({})", properties.shutdownTimeout(),
                    timeoutOrFailure.getClass().getSimpleName());
        }
        long left = pending.size() + buffer.size();
        if (left > 0) {
            unwrittenAtShutdown.addAndGet(left);
            log.warn("Request-log persistence stopped with {} record(s) not written; they are lost (best effort)",
                    left);
        }
        log.info("Request-log persistence stopped after {} ms: written={} droppedOnOverflow={} rejected={} "
                        + "duplicatesSkipped={} unwrittenAtShutdown={}",
                Duration.ofNanos(System.nanoTime() - startNanos).toMillis(), written.get(), buffer.dropped(),
                rejected.get(), duplicatesSkipped.get(), unwrittenAtShutdown.get());
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public int getPhase() {
        return PHASE;
    }

    /** Writes batches until fewer than a full batch is left (a partial batch waits for the next tick). */
    Mono<Void> writeAvailable() {
        return Mono.defer(() -> {
            wakeRequested.set(false);
            reportDrops();
            List<RequestLogEntry> batch = nextBatch();
            if (batch.isEmpty()) {
                return Mono.empty();
            }
            return writeWithRetry(batch).then(Mono.defer(
                    () -> buffer.size() >= properties.batchSize() ? writeAvailable() : Mono.<Void>empty()));
        });
    }

    /** Writes everything that is left, retrying quickly; bounded by the caller's timeout. */
    Mono<Void> flushAll() {
        return Mono.defer(() -> {
            List<RequestLogEntry> batch = nextBatch();
            if (batch.isEmpty()) {
                return Mono.empty();
            }
            return writeOnce(batch)
                    .retryWhen(Retry.fixedDelay(Long.MAX_VALUE, SHUTDOWN_RETRY_DELAY)
                            .doBeforeRetry(signal -> failedAttempts.incrementAndGet()))
                    .doOnNext(result -> completed(batch, result))
                    .then(flushAll());
        });
    }

    private List<RequestLogEntry> nextBatch() {
        if (pending.isEmpty()) {
            pending = List.copyOf(buffer.drain(properties.batchSize()));
        }
        return pending;
    }

    private Mono<Void> writeWithRetry(List<RequestLogEntry> batch) {
        return writeOnce(batch)
                .retryWhen(Retry.backoff(Long.MAX_VALUE, properties.retryInitialBackoff())
                        .maxBackoff(properties.retryMaxBackoff())
                        .doBeforeRetry(signal -> failed(signal.failure(), batch)))
                .doOnNext(result -> completed(batch, result))
                .then();
    }

    /** One attempt: the batch in one statement, or row by row if the database rejects some of the data. */
    private Mono<BatchResult> writeOnce(List<RequestLogEntry> batch) {
        // Deferred: every retry calls the repository again with the same records (and log ids).
        return Mono.defer(() -> repository.insertAll(batch))
                .timeout(properties.insertTimeout())
                .map(inserted -> new BatchResult(inserted, 0))
                .onErrorResume(RequestLogWriter::isDataError, failure -> writeRowByRow(batch));
    }

    private Mono<BatchResult> writeRowByRow(List<RequestLogEntry> batch) {
        return Flux.fromIterable(batch)
                .concatMap(entry -> Mono.defer(() -> repository.insertAll(List.of(entry)))
                        .timeout(properties.insertTimeout())
                        .map(inserted -> new BatchResult(inserted, 0))
                        .onErrorResume(RequestLogWriter::isDataError, failure -> {
                            log.warn("Request-log record rejected by the database and dropped: sqlState={} "
                                    + "logId={} requestId={}", sqlState(failure), entry.logId(), entry.requestId());
                            return Mono.just(new BatchResult(0, 1));
                        }))
                .reduce(new BatchResult(0, 0), BatchResult::plus);
    }

    private void completed(List<RequestLogEntry> batch, BatchResult result) {
        written.addAndGet(result.inserted());
        rejected.addAndGet(result.rejected());
        duplicatesSkipped.addAndGet(batch.size() - result.inserted() - result.rejected());
        pending = List.of();
        if (failing.compareAndSet(true, false)) {
            log.info("Request-log persistence recovered: {} record(s) written in the retried batch, {} waiting, "
                    + "{} dropped on overflow so far", result.inserted(), buffer.size(), buffer.dropped());
        }
    }

    private void failed(Throwable failure, List<RequestLogEntry> batch) {
        failedAttempts.incrementAndGet();
        if (failing.compareAndSet(false, true)) {
            // Only the exception type: messages can contain connection details.
            log.warn("Request-log persistence failing ({}): retrying a batch of {} with backoff up to {}; {} record(s) "
                            + "waiting, the oldest are dropped when {} are waiting",
                    failure.getClass().getSimpleName(), batch.size(), properties.retryMaxBackoff(), buffer.size(),
                    properties.bufferCapacity());
        } else {
            log.debug("Request-log batch retry failed again ({})", failure.getClass().getSimpleName());
        }
    }

    private void reportDrops() {
        long dropped = buffer.dropped();
        long previous = reportedDrops.get();
        long now = System.nanoTime();
        if (dropped > previous && now - lastDropReportNanos >= DROP_REPORT_INTERVAL.toNanos()
                && reportedDrops.compareAndSet(previous, dropped)) {
            lastDropReportNanos = now;
            log.warn("Request-log buffer full: {} record(s) dropped since the last report ({} in total)",
                    dropped - previous, dropped);
        }
    }

    /** SQLState class 22 (data exception) or 23 (integrity constraint): retrying the same row cannot succeed. */
    static boolean isDataError(Throwable failure) {
        String state = sqlState(failure);
        return state != null && (state.startsWith("22") || state.startsWith("23"));
    }

    private static String sqlState(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof R2dbcException r2dbc) {
                return r2dbc.getSqlState();
            }
        }
        return null;
    }

    public long written() {
        return written.get();
    }

    public long duplicatesSkipped() {
        return duplicatesSkipped.get();
    }

    public long rejected() {
        return rejected.get();
    }

    public long failedAttempts() {
        return failedAttempts.get();
    }

    public long unwrittenAtShutdown() {
        return unwrittenAtShutdown.get();
    }

    /** Records held by the writer: the batch in flight or being retried. */
    public int inFlight() {
        return pending.size();
    }

    private record BatchResult(long inserted, long rejected) {
        BatchResult plus(BatchResult other) {
            return new BatchResult(inserted + other.inserted, rejected + other.rejected);
        }
    }
}
