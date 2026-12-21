package com.richasingh.apigateway.admin.requestlog;

import java.time.Instant;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.Repository;

/**
 * Read-only repository: it extends the bare {@link Repository} marker instead of {@code JpaRepository},
 * so no save or delete methods exist for request logs in the admin service.
 */
public interface RequestLogRepository extends Repository<RequestLog, Long> {

    /** Served by the index {@code ix_request_logs_client_created}. Range is [from, to). */
    Page<RequestLog> findByClientIdAndCreatedAtGreaterThanEqualAndCreatedAtLessThan(
            UUID clientId, Instant from, Instant to, Pageable pageable);

    long count();
}
