package com.richasingh.apigateway.admin.analytics;

import com.richasingh.apigateway.admin.analytics.AnalyticsResponses.ClientUsage;
import com.richasingh.apigateway.admin.analytics.AnalyticsResponses.Latency;
import com.richasingh.apigateway.admin.analytics.AnalyticsResponses.OutcomeCount;
import com.richasingh.apigateway.admin.analytics.AnalyticsResponses.RequestLogView;
import com.richasingh.apigateway.admin.analytics.AnalyticsResponses.ServiceUsage;
import com.richasingh.apigateway.admin.analytics.AnalyticsResponses.StatusCount;
import com.richasingh.apigateway.admin.analytics.AnalyticsResponses.Summary;
import com.richasingh.apigateway.admin.analytics.AnalyticsResponses.TimeBucket;
import com.richasingh.apigateway.common.model.RequestOutcome;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Read-only SQL over {@code request_logs} for the analytics API.
 *
 * <ul>
 *   <li><b>No SQL injection</b>: the statements are fixed text; every value from a request is a bound parameter.
 *       Optional filters add fixed fragments, never request text.</li>
 *   <li><b>No unbounded scans</b>: every statement is restricted to {@code created_at} in {@code [from, to)} (at most
 *       {@code max-range}), which the indexes on {@code created_at} serve; with a client or service filter, the
 *       {@code (client_id, created_at)} and {@code (service_id, created_at)} indexes. Request listing reads the
 *       {@code (created_at DESC, id DESC)} index (V8) and stops after the page.</li>
 *   <li><b>Bounded time</b>: every statement has a timeout ({@code query-timeout}).</li>
 * </ul>
 */
@Repository
public class AnalyticsRepository {

    /** Aligns time buckets to UTC (2000-01-01 is a whole number of days, hours and minutes after the epoch). */
    private static final String BUCKET_ORIGIN = "TIMESTAMPTZ '2000-01-01 00:00:00+00'";

    private final NamedParameterJdbcTemplate jdbc;

    public AnalyticsRepository(DataSource dataSource, AnalyticsProperties properties) {
        JdbcTemplate template = new JdbcTemplate(dataSource);
        template.setQueryTimeout((int) properties.queryTimeout().toSeconds());
        this.jdbc = new NamedParameterJdbcTemplate(template);
    }

    /**
     * Which rows a query covers. {@code failedOnly}: every outcome except {@code SUCCESS}. The other filters are
     * optional ({@code null} = any).
     */
    public record Filter(AnalyticsWindow window, UUID clientId, UUID serviceId, boolean failedOnly,
            RequestOutcome outcome, Integer statusCode, String method) {

        static Filter of(AnalyticsWindow window) {
            return new Filter(window, null, null, false, null, null, null);
        }

        Filter forClient(UUID id) {
            return new Filter(window, id, serviceId, failedOnly, outcome, statusCode, method);
        }

        Filter forService(UUID id) {
            return new Filter(window, clientId, id, failedOnly, outcome, statusCode, method);
        }

        Filter failed() {
            return new Filter(window, clientId, serviceId, true, outcome, statusCode, method);
        }
    }

    private record Query(String where, MapSqlParameterSource parameters) {
    }

    private static Query where(Filter filter) {
        StringBuilder where = new StringBuilder("r.created_at >= :from AND r.created_at < :to");
        MapSqlParameterSource parameters = new MapSqlParameterSource()
                .addValue("from", OffsetDateTime.ofInstant(filter.window().from(), ZoneOffset.UTC))
                .addValue("to", OffsetDateTime.ofInstant(filter.window().to(), ZoneOffset.UTC));
        if (filter.clientId() != null) {
            where.append(" AND r.client_id = :clientId");
            parameters.addValue("clientId", filter.clientId());
        }
        if (filter.serviceId() != null) {
            where.append(" AND r.service_id = :serviceId");
            parameters.addValue("serviceId", filter.serviceId());
        }
        if (filter.failedOnly()) {
            where.append(" AND r.outcome <> 'SUCCESS'");
        }
        if (filter.outcome() != null) {
            where.append(" AND r.outcome = :outcome");
            parameters.addValue("outcome", filter.outcome().name());
        }
        if (filter.statusCode() != null) {
            where.append(" AND r.status_code = :statusCode");
            parameters.addValue("statusCode", filter.statusCode().shortValue());
        }
        if (filter.method() != null) {
            where.append(" AND r.method = :method");
            parameters.addValue("method", filter.method());
        }
        return new Query(where.toString(), parameters);
    }

    public Summary summary(Filter filter) {
        Query query = where(filter);
        return jdbc.queryForObject("""
                SELECT count(*) AS total,
                       count(*) FILTER (WHERE r.outcome = 'SUCCESS') AS successful,
                       count(*) FILTER (WHERE r.outcome = 'RATE_LIMITED') AS rate_limited,
                       count(*) FILTER (WHERE r.outcome = 'RATE_LIMIT_UNAVAILABLE') AS rate_limit_unavailable,
                       count(*) FILTER (WHERE r.rate_limit_degraded) AS degraded,
                       avg(r.latency_ms)::float8 AS avg_latency,
                       min(r.latency_ms) AS min_latency,
                       max(r.latency_ms) AS max_latency
                FROM request_logs r
                WHERE %s
                """.formatted(query.where()), query.parameters(), (rs, row) -> {
            long total = rs.getLong("total");
            long successful = rs.getLong("successful");
            return new Summary(total, successful, total - successful, rate(successful, total),
                    rs.getLong("rate_limited"), rs.getLong("rate_limit_unavailable"), rs.getLong("degraded"),
                    new Latency(nullableDouble(rs, "avg_latency"), nullableInt(rs, "min_latency"),
                            nullableInt(rs, "max_latency")));
        });
    }

    public List<StatusCount> statusCodes(Filter filter) {
        Query query = where(filter);
        return jdbc.query("""
                SELECT r.status_code, count(*) AS n FROM request_logs r WHERE %s
                GROUP BY r.status_code ORDER BY r.status_code
                """.formatted(query.where()), query.parameters(),
                (rs, row) -> new StatusCount(rs.getInt("status_code"), rs.getLong("n")));
    }

    public List<OutcomeCount> outcomes(Filter filter) {
        Query query = where(filter);
        return jdbc.query("""
                SELECT r.outcome, count(*) AS n FROM request_logs r WHERE %s
                GROUP BY r.outcome ORDER BY n DESC, r.outcome
                """.formatted(query.where()), query.parameters(),
                (rs, row) -> new OutcomeCount(RequestOutcome.valueOf(rs.getString("outcome")), rs.getLong("n")));
    }

    /** Non-empty buckets only, keyed by bucket start; the service fills the gaps with zeros. */
    public Map<Instant, TimeBucket> timeSeries(Filter filter) {
        Query query = where(filter);
        query.parameters().addValue("step", filter.window().interval().sqlInterval());
        List<TimeBucket> buckets = jdbc.query("""
                SELECT date_bin(CAST(:step AS interval), r.created_at, %s) AS bucket,
                       count(*) AS total,
                       count(*) FILTER (WHERE r.outcome <> 'SUCCESS') AS failed,
                       avg(r.latency_ms)::float8 AS avg_latency
                FROM request_logs r WHERE %s
                GROUP BY bucket ORDER BY bucket
                """.formatted(BUCKET_ORIGIN, query.where()), query.parameters(),
                (rs, row) -> new TimeBucket(instant(rs, "bucket"), rs.getLong("total"), rs.getLong("failed"),
                        nullableDouble(rs, "avg_latency")));
        Map<Instant, TimeBucket> byStart = new java.util.LinkedHashMap<>();
        buckets.forEach(bucket -> byStart.put(bucket.start(), bucket));
        return byStart;
    }

    public List<ClientUsage> clients(Filter filter, int limit) {
        Query query = where(filter);
        query.parameters().addValue("limit", limit);
        return jdbc.query("""
                SELECT t.client_id, c.name, t.total, t.failed, t.rate_limited
                FROM (SELECT r.client_id, count(*) AS total,
                             count(*) FILTER (WHERE r.outcome <> 'SUCCESS') AS failed,
                             count(*) FILTER (WHERE r.outcome = 'RATE_LIMITED') AS rate_limited
                      FROM request_logs r
                      WHERE %s AND r.client_id IS NOT NULL
                      GROUP BY r.client_id
                      ORDER BY total DESC, r.client_id
                      LIMIT :limit) t
                LEFT JOIN clients c ON c.id = t.client_id
                ORDER BY t.total DESC, t.client_id
                """.formatted(query.where()), query.parameters(),
                (rs, row) -> new ClientUsage(rs.getObject("client_id", UUID.class), rs.getString("name"),
                        rs.getLong("total"), rs.getLong("failed"), rs.getLong("rate_limited")));
    }

    public List<ServiceUsage> services(Filter filter, int limit) {
        Query query = where(filter);
        query.parameters().addValue("limit", limit);
        return jdbc.query("""
                SELECT t.service_id, b.name, b.route_id, t.total, t.failed, t.rate_limited
                FROM (SELECT r.service_id, count(*) AS total,
                             count(*) FILTER (WHERE r.outcome <> 'SUCCESS') AS failed,
                             count(*) FILTER (WHERE r.outcome = 'RATE_LIMITED') AS rate_limited
                      FROM request_logs r
                      WHERE %s AND r.service_id IS NOT NULL
                      GROUP BY r.service_id
                      ORDER BY total DESC, r.service_id
                      LIMIT :limit) t
                LEFT JOIN backend_services b ON b.id = t.service_id
                ORDER BY t.total DESC, t.service_id
                """.formatted(query.where()), query.parameters(),
                (rs, row) -> new ServiceUsage(rs.getObject("service_id", UUID.class), rs.getString("name"),
                        rs.getString("route_id"), rs.getLong("total"), rs.getLong("failed"),
                        rs.getLong("rate_limited")));
    }

    /** Newest first; ties on the timestamp are broken by id, so pages never overlap or skip rows. */
    public List<RequestLogView> requests(Filter filter, int limit, long offset) {
        Query query = where(filter);
        query.parameters().addValue("limit", limit).addValue("offset", offset);
        return jdbc.query("""
                SELECT r.id, r.log_id, r.request_id, r.created_at, r.method, r.path, r.status_code, r.outcome,
                       r.latency_ms, r.client_id, r.api_key_id, r.service_id, r.route_id, r.rate_limit_degraded,
                       host(r.client_ip) AS client_ip, r.gateway_instance
                FROM request_logs r WHERE %s
                ORDER BY r.created_at DESC, r.id DESC
                LIMIT :limit OFFSET :offset
                """.formatted(query.where()), query.parameters(),
                (rs, row) -> new RequestLogView(rs.getLong("id"), rs.getObject("log_id", UUID.class),
                        rs.getObject("request_id", UUID.class), instant(rs, "created_at"), rs.getString("method"),
                        rs.getString("path"), rs.getInt("status_code"),
                        RequestOutcome.valueOf(rs.getString("outcome")), rs.getInt("latency_ms"),
                        rs.getObject("client_id", UUID.class), rs.getObject("api_key_id", UUID.class),
                        rs.getObject("service_id", UUID.class), rs.getString("route_id"),
                        rs.getBoolean("rate_limit_degraded"), rs.getString("client_ip"),
                        rs.getString("gateway_instance")));
    }

    public long count(Filter filter) {
        Query query = where(filter);
        Long count = jdbc.queryForObject("SELECT count(*) FROM request_logs r WHERE " + query.where(),
                query.parameters(), Long.class);
        return count == null ? 0 : count;
    }

    public Optional<String> clientName(UUID clientId) {
        return jdbc.query("SELECT name FROM clients WHERE id = :id", Map.of("id", clientId),
                (rs, row) -> rs.getString("name")).stream().findFirst();
    }

    /** Name and route id of a backend service, if it exists. */
    public Optional<String[]> serviceNameAndRoute(UUID serviceId) {
        return jdbc.query("SELECT name, route_id FROM backend_services WHERE id = :id", Map.of("id", serviceId),
                (rs, row) -> new String[] {rs.getString("name"), rs.getString("route_id")}).stream().findFirst();
    }

    static double rate(long part, long total) {
        return total == 0 ? 0.0 : Math.round(part * 10_000.0 / total) / 10_000.0;
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, OffsetDateTime.class).toInstant();
    }

    private static Double nullableDouble(ResultSet rs, String column) throws SQLException {
        double value = rs.getDouble(column);
        return rs.wasNull() ? null : Math.round(value * 100.0) / 100.0;
    }

    private static Integer nullableInt(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }
}
