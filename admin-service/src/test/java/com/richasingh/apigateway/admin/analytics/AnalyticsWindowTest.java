package com.richasingh.apigateway.admin.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.richasingh.apigateway.admin.analytics.AnalyticsWindow.Interval;
import com.richasingh.apigateway.admin.shared.web.FieldErrorException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class AnalyticsWindowTest {

    private static final Instant NOW = Instant.parse("2026-12-22T10:30:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final AnalyticsProperties LIMITS = new AnalyticsProperties(Duration.ofSeconds(10),
            Duration.ofHours(24), Duration.ofDays(31), 1500, 10_000, 10, 100, Duration.ofMinutes(5));

    @Test
    void withoutARangeTheLastDayIsUsedWithTheFinestFittingInterval() {
        AnalyticsWindow window = AnalyticsWindow.resolve(null, null, null, CLOCK, LIMITS);

        assertThat(window.from()).isEqualTo(NOW.minus(Duration.ofHours(24)));
        assertThat(window.to()).isEqualTo(NOW);
        assertThat(window.interval()).isEqualTo(Interval.MINUTE); // 1441 buckets <= 1500
    }

    @Test
    void onlyOneBoundDerivesTheOtherFromTheDefaultRange() {
        Instant from = NOW.minus(Duration.ofDays(3));
        assertThat(AnalyticsWindow.resolve(from, null, null, CLOCK, LIMITS).to()).isEqualTo(from.plus(Duration.ofHours(24)));
        // A derived end in the future is cut to now.
        Instant recent = NOW.minus(Duration.ofHours(1));
        assertThat(AnalyticsWindow.resolve(recent, null, null, CLOCK, LIMITS).to()).isEqualTo(NOW);
        Instant to = NOW.minus(Duration.ofDays(2));
        assertThat(AnalyticsWindow.resolve(null, to, null, CLOCK, LIMITS).from()).isEqualTo(to.minus(Duration.ofHours(24)));
    }

    @Test
    void theIntervalBecomesCoarserForLongerRanges() {
        assertThat(AnalyticsWindow.resolve(NOW.minus(Duration.ofDays(7)), NOW, null, CLOCK, LIMITS).interval())
                .isEqualTo(Interval.HOUR);
        assertThat(AnalyticsWindow.resolve(NOW.minus(Duration.ofDays(31)), NOW, null, CLOCK, LIMITS).interval())
                .isEqualTo(Interval.HOUR); // 745 hourly buckets
        AnalyticsProperties fewBuckets = new AnalyticsProperties(Duration.ofSeconds(10), Duration.ofHours(24),
                Duration.ofDays(31), 100, 10_000, 10, 100, Duration.ofMinutes(5));
        assertThat(AnalyticsWindow.resolve(NOW.minus(Duration.ofDays(31)), NOW, null, CLOCK, fewBuckets).interval())
                .isEqualTo(Interval.DAY);
    }

    @Test
    void invalidRangesAreRejectedWithTheFieldName() {
        assertInvalid(NOW, NOW, null, "from");
        assertInvalid(NOW, NOW.minusSeconds(1), null, "from");
        assertInvalid(NOW.minus(Duration.ofDays(31)).minusSeconds(1), NOW, null, "to");
        assertInvalid(NOW, NOW.plus(Duration.ofMinutes(6)), null, "to");
        assertInvalid(NOW.minus(Duration.ofDays(2)), NOW, Interval.MINUTE, "interval");
        // Extreme instants are refused before any arithmetic could overflow.
        assertInvalid(Instant.MIN, null, null, "from");
        assertInvalid(null, Instant.MIN, null, "to");
        assertInvalid(Instant.MAX, null, null, "from");
        assertInvalid(null, Instant.MAX, null, "to");
        assertInvalid(Instant.parse("1999-12-31T23:59:59Z"), NOW, null, "from");
        assertInvalid(NOW.plus(Duration.ofHours(1)), null, null, "from");
        // Small clock differences are tolerated.
        assertThat(AnalyticsWindow.resolve(NOW.minusSeconds(60), NOW.plus(Duration.ofMinutes(4)), null, CLOCK, LIMITS))
                .isNotNull();
        // Exactly the maximum range is allowed.
        assertThat(AnalyticsWindow.resolve(NOW.minus(Duration.ofDays(31)), NOW, null, CLOCK, LIMITS)).isNotNull();
    }

    @Test
    void propertiesRejectUnsafeLimits() {
        assertThatThrownBy(() -> new AnalyticsProperties(Duration.ZERO, Duration.ofHours(24), Duration.ofDays(31),
                1500, 10_000, 10, 100, Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AnalyticsProperties(Duration.ofMillis(500), Duration.ofHours(24),
                Duration.ofDays(31), 1500, 10_000, 10, 100, Duration.ZERO)).hasMessageContaining("query-timeout");
        assertThatThrownBy(() -> new AnalyticsProperties(Duration.ofSeconds(10), Duration.ofDays(40),
                Duration.ofDays(31), 1500, 10_000, 10, 100, Duration.ZERO)).hasMessageContaining("default-range");
        assertThatThrownBy(() -> new AnalyticsProperties(Duration.ofSeconds(10), Duration.ofHours(24),
                Duration.ofDays(31), 1500, 10_000_000, 10, 100, Duration.ZERO))
                .hasMessageContaining("max-result-window");
        assertThatThrownBy(() -> new AnalyticsProperties(Duration.ofSeconds(10), Duration.ofHours(24),
                Duration.ofDays(31), 1500, 10_000, 0, 100, Duration.ZERO)).hasMessageContaining("top-limit");
        assertThatThrownBy(() -> new AnalyticsProperties(Duration.ofSeconds(10), Duration.ofHours(24),
                Duration.ofDays(31), 1500, 10_000, 10, 100, Duration.ofMinutes(-1)))
                .hasMessageContaining("future-tolerance");
    }

    @Test
    void ratesAreRoundedToFourDecimalsAndZeroForNoRequests() {
        assertThat(AnalyticsRepository.rate(9, 14)).isEqualTo(0.6429);
        assertThat(AnalyticsRepository.rate(0, 0)).isZero();
        assertThat(AnalyticsRepository.rate(5, 5)).isEqualTo(1.0);
    }

    private static void assertInvalid(Instant from, Instant to, Interval interval, String field) {
        assertThatThrownBy(() -> AnalyticsWindow.resolve(from, to, interval, CLOCK, LIMITS))
                .isInstanceOf(FieldErrorException.class)
                .satisfies(ex -> assertThat(((FieldErrorException) ex).getField()).isEqualTo(field));
    }
}
