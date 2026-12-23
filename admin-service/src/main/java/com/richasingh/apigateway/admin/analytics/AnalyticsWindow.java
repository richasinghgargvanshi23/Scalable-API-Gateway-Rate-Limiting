package com.richasingh.apigateway.admin.analytics;

import com.richasingh.apigateway.admin.shared.web.FieldErrorException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * The validated time range {@code [from, to)} of an analytics request and the bucket size of its time series.
 *
 * <p>Rules: {@code from} must be before {@code to}; the range may be at most {@code max-range}; {@code to} may lie
 * at most {@code future-tolerance} in the future; the series may have at most {@code max-buckets} buckets. Without
 * {@code from} and {@code to} the last {@code default-range} is used; with only one of them, the other is derived
 * from {@code default-range}. Without {@code interval}, the finest of minute, hour and day that fits is chosen.
 */
public record AnalyticsWindow(Instant from, Instant to, Interval interval) {

    /** Bucket size of a volume-over-time series. */
    public enum Interval {
        MINUTE(Duration.ofMinutes(1), "1 minute"),
        HOUR(Duration.ofHours(1), "1 hour"),
        DAY(Duration.ofDays(1), "1 day");

        private final Duration length;
        private final String sqlInterval;

        Interval(Duration length, String sqlInterval) {
            this.length = length;
            this.sqlInterval = sqlInterval;
        }

        public Duration length() {
            return length;
        }

        /** A fixed PostgreSQL interval literal (never built from request input). */
        String sqlInterval() {
            return sqlInterval;
        }
    }

    /** Earliest accepted instant: older values are certainly mistakes, and extreme ones would overflow. */
    static final Instant EARLIEST = Instant.parse("2000-01-01T00:00:00Z");

    public static AnalyticsWindow resolve(Instant from, Instant to, Interval interval, Clock clock,
            AnalyticsProperties limits) {
        Instant now = clock.instant();
        Instant latest = now.plus(limits.futureTolerance());
        // Checked first, so that the arithmetic below can never overflow.
        if (from != null && (from.isBefore(EARLIEST) || from.isAfter(latest))) {
            throw FieldErrorException.invalid("from", "must be between " + EARLIEST + " and now");
        }
        if (to != null && to.isBefore(EARLIEST)) {
            throw FieldErrorException.invalid("to", "must not be before " + EARLIEST);
        }
        if (to != null && to.isAfter(latest)) {
            throw FieldErrorException.invalid("to", "must not be in the future");
        }
        Instant end = to != null ? to : from != null ? min(from.plus(limits.defaultRange()), now) : now;
        Instant start = from != null ? from : end.minus(limits.defaultRange());
        if (!start.isBefore(end)) {
            throw FieldErrorException.invalid("from", "must be before 'to'");
        }
        Duration range = Duration.between(start, end);
        if (range.compareTo(limits.maxRange()) > 0) {
            throw FieldErrorException.invalid("to", "the range from 'from' to 'to' must not exceed "
                    + limits.maxRange().toDays() + " days");
        }
        Interval bucket = interval != null ? interval : finestFitting(range, limits.maxBuckets());
        if (buckets(range, bucket) > limits.maxBuckets()) {
            throw FieldErrorException.invalid("interval", "gives more than " + limits.maxBuckets()
                    + " buckets for this range; use a larger interval");
        }
        return new AnalyticsWindow(start, end, bucket);
    }

    private static Instant min(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    private static Interval finestFitting(Duration range, int maxBuckets) {
        for (Interval candidate : Interval.values()) {
            if (buckets(range, candidate) <= maxBuckets) {
                return candidate;
            }
        }
        return Interval.DAY;
    }

    /** Number of aligned buckets that overlap a range of this length (at most one more than its quotient). */
    static long buckets(Duration range, Interval interval) {
        return range.toMillis() / interval.length().toMillis() + 1;
    }
}
