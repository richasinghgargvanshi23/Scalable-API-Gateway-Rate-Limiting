package com.richasingh.apigateway.gateway.logging;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wiring of the request-log pipeline: the bounded buffer and its counters as Micrometer meters
 * ({@code gateway.request_logs.*}). The meters are registered here; exposing them (Prometheus) is Phase 10.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RequestLogProperties.class)
public class RequestLogConfiguration {

    @Bean
    RequestLogBuffer requestLogBuffer(RequestLogProperties properties) {
        return new RequestLogBuffer(properties.bufferCapacity());
    }

    @Bean
    MeterBinder requestLogMeters(RequestLogBuffer buffer, RequestLogWriter writer, RequestLogRecorder recorder) {
        return registry -> {
            FunctionCounter.builder("gateway.request_logs.accepted", buffer, RequestLogBuffer::accepted)
                    .description("Request-log records buffered for writing").register(registry);
            FunctionCounter.builder("gateway.request_logs.dropped", buffer, RequestLogBuffer::dropped)
                    .description("Records dropped because the buffer was full (oldest first)").register(registry);
            FunctionCounter.builder("gateway.request_logs.written", writer, RequestLogWriter::written)
                    .description("Records inserted into request_logs").register(registry);
            FunctionCounter.builder("gateway.request_logs.duplicates_skipped", writer,
                            RequestLogWriter::duplicatesSkipped)
                    .description("Records of a retried batch that were already stored (skipped by log_id)")
                    .register(registry);
            FunctionCounter.builder("gateway.request_logs.rejected", writer, RequestLogWriter::rejected)
                    .description("Records the database refused; dropped").register(registry);
            FunctionCounter.builder("gateway.request_logs.write_failures", writer, RequestLogWriter::failedAttempts)
                    .description("Failed batch write attempts (each is retried)").register(registry);
            FunctionCounter.builder("gateway.request_logs.unwritten_at_shutdown", writer,
                            RequestLogWriter::unwrittenAtShutdown)
                    .description("Records still unwritten when the shutdown flush ended; lost").register(registry);
            FunctionCounter.builder("gateway.request_logs.capture_failures", recorder,
                            RequestLogRecorder::captureFailures)
                    .description("Requests for which no record could be created").register(registry);
            Gauge.builder("gateway.request_logs.buffered", buffer, RequestLogBuffer::size)
                    .description("Records waiting to be written").register(registry);
        };
    }
}
