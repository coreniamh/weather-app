package com.weatherstation.config;

import com.weatherstation.service.QueryRange;
import com.weatherstation.web.InvalidQueryException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The date-range rules, as arithmetic.
 *
 * <p>No Spring and no database here on purpose. Every rule the brief states about ranges lives in
 * one pure function, so the edges can be probed a second either side at the cost of a method call.
 * The same assertions through HTTP would need a running context and would prove less, because a
 * 400 from the wrong rule looks identical to a 400 from the right one.
 */
class QueryRangeTest {

    private static final Instant NOW = Instant.parse("2026-12-18T12:00:00Z");

    private static final WeatherProperties PROPERTIES = new WeatherProperties(
            new WeatherProperties.Query(31, 1),
            new WeatherProperties.Retention(4),
            new WeatherProperties.Ingest(1000, 4_194_304L, Duration.ofMinutes(5), 20, 100));

    /** now - 35 days: the oldest instant any query may start at. */
    private static final Instant HORIZON = NOW.minus(Duration.ofDays(35));

    private static QueryRange resolve(Instant from, Instant to) {
        return QueryRange.resolve(from, to, NOW, PROPERTIES);
    }

    private static Instant daysAgo(long days) {
        return NOW.minus(Duration.ofDays(days));
    }

    @Nested
    @DisplayName("defaults and partial bounds")
    class Defaults {

        @Test
        @DisplayName("no range at all is exactly the trailing 24 hours")
        void noRange() {
            QueryRange range = resolve(null, null);
            assertThat(range.to()).isEqualTo(NOW);
            assertThat(range.from()).isEqualTo(NOW.minus(Duration.ofHours(24)));
        }

        @Test
        @DisplayName("BREAK: a clock reading with nanoseconds yields a whole-second window")
        void subSecondClockIsTruncated() {
            Instant noisy = Instant.parse("2026-12-18T12:00:00.365914052Z");
            QueryRange range = QueryRange.resolve(null, null, noisy, PROPERTIES);

            assertThat(range.to()).isEqualTo(Instant.parse("2026-12-18T12:00:00Z"));
            assertThat(range.from()).isEqualTo(Instant.parse("2026-12-17T12:00:00Z"));
            assertThat(range.to().getNano()).as("echoed window must be clean").isZero();
        }

        @Test
        @DisplayName("BREAK: a `from` carrying millis is accepted, not refused as 1439 minutes")
        void subSecondFromIsAccepted() {
            // The commonest query a client can write: Instant.now().minus(1, DAYS), serialised
            // with milliseconds. The span rule is stated in days and is checked at second
            // resolution, so 250ms does not make this window too short.
            Instant from = Instant.parse("2026-12-17T12:00:00.250Z");

            QueryRange range = resolve(from, null);

            assertThat(range.to()).isEqualTo(NOW);
            assertThat(range.from())
                    .as("the window is answered as asked, not rounded")
                    .isEqualTo(from);
        }

        @Test
        @DisplayName("BREAK: a sub-second `to` is honoured, not quietly shrunk by up to a second")
        void suppliedBoundsAreNotRounded() {
            // Rounding `to` down to the second closed this window before a reading stored at
            // .500 -- a reading the caller had explicitly drawn the window around. The dedup key
            // is nanosecond-resolution, so readings exist at a resolution the query must address.
            QueryRange range = resolve(Instant.parse("2026-12-16T12:00:00.123456789Z"),
                    Instant.parse("2026-12-18T12:00:00.987654321Z"));

            assertThat(range.from()).isEqualTo(Instant.parse("2026-12-16T12:00:00.123456789Z"));
            assertThat(range.to()).isEqualTo(Instant.parse("2026-12-18T12:00:00.987654321Z"));
        }

        @Test
        @DisplayName("BREAK: sub-second paging stays a partition, with no gap and no overlap")
        void subSecondWindowsStillPartition() {
            // Neither bound is moved, so the `to` of one window is exactly the `from` of the
            // next. Rounding either edge would open a gap or double-count the instant between.
            Instant boundary = Instant.parse("2026-12-17T12:00:00.400Z");
            QueryRange earlier = resolve(Instant.parse("2026-12-16T12:00:00.400Z"), boundary);
            QueryRange later = resolve(boundary, Instant.parse("2026-12-18T12:00:00.400Z"));

            assertThat(earlier.to()).isEqualTo(later.from());
        }

        @Test
        @DisplayName("from only runs to now")
        void fromOnly() {
            QueryRange range = resolve(daysAgo(7), null);
            assertThat(range.from()).isEqualTo(daysAgo(7));
            assertThat(range.to()).isEqualTo(NOW);
        }

        @Test
        @DisplayName("to only runs back one day from it")
        void toOnly() {
            Instant to = daysAgo(3);
            QueryRange range = resolve(null, to);
            assertThat(range.to()).isEqualTo(to);
            assertThat(range.from()).isEqualTo(to.minus(Duration.ofDays(1)));
        }
    }

    @Nested
    @DisplayName("the one-day to 31-day span rule")
    class SpanRule {

        @Test
        @DisplayName("exactly one day and exactly 31 days are both accepted")
        void boundsAreInclusive() {
            assertThatCode(() -> resolve(daysAgo(1), NOW)).doesNotThrowAnyException();
            assertThatCode(() -> resolve(daysAgo(31), NOW)).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("BREAK: one second under a day and one second over 31 days are both refused")
        void bothEdgesRejected() {
            assertThatThrownBy(() -> resolve(NOW.minus(Duration.ofDays(1)).plusSeconds(1), NOW))
                    .isInstanceOf(InvalidQueryException.class)
                    .hasMessageContaining("minimum is 1 day");

            assertThatThrownBy(() -> resolve(NOW.minus(Duration.ofDays(31)).minusSeconds(1), NOW))
                    .isInstanceOf(InvalidQueryException.class)
                    .hasMessageContaining("maximum is 31 days");
        }

        @Test
        @DisplayName("a 12-hour range is refused and the message names the actual span")
        void tooShort() {
            assertThatThrownBy(() -> resolve(NOW.minus(Duration.ofHours(12)), NOW))
                    .isInstanceOf(InvalidQueryException.class)
                    .hasMessageContaining("720 minute(s)");
        }

        @Test
        @DisplayName("BREAK: the message never says a refused span equals the maximum")
        void refusalMessageDoesNotContradictItself() {
            // 31 days and one second. Rounding the remainder away produced "spans 31 day(s)
            // 0 hour(s); the maximum is 31 days" -- a refusal that states the span is legal.
            assertThatThrownBy(() -> resolve(NOW.minus(Duration.ofDays(31)).minusSeconds(1), NOW))
                    .isInstanceOf(InvalidQueryException.class)
                    .hasMessageContaining("31 day(s) 1 second(s)")
                    .hasMessageNotContaining("31 day(s) 0 hour(s);");
        }

        @Test
        @DisplayName("an exact span reads as whole days, with no trailing zero components")
        void exactSpanReadsCleanly() {
            assertThatThrownBy(() -> resolve(NOW.minus(Duration.ofDays(32)), NOW))
                    .isInstanceOf(InvalidQueryException.class)
                    .hasMessageContaining("spans 32 day(s);");
        }

        @Test
        @DisplayName("BREAK: a zero-length range is refused, not answered with one instant")
        void zeroLength() {
            assertThatThrownBy(() -> resolve(NOW, NOW))
                    .isInstanceOf(InvalidQueryException.class)
                    .hasMessageContaining("minimum");
        }

        @Test
        @DisplayName("BREAK: from after to is refused before any span arithmetic")
        void reversed() {
            assertThatThrownBy(() -> resolve(NOW, daysAgo(7)))
                    .isInstanceOf(InvalidQueryException.class)
                    .hasMessageContaining("runs forwards in time");
        }
    }

    @Nested
    @DisplayName("the retention horizon")
    class Horizon {

        @Test
        @DisplayName("a range starting exactly at the horizon is accepted")
        void atHorizon() {
            assertThatCode(() -> resolve(HORIZON, HORIZON.plus(Duration.ofDays(31))))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("BREAK: one second before the horizon is refused")
        void oneSecondBeforeHorizon() {
            assertThatThrownBy(() -> resolve(HORIZON.minusSeconds(1),
                    HORIZON.minusSeconds(1).plus(Duration.ofDays(31))))
                    .isInstanceOf(InvalidQueryException.class)
                    .hasMessageContaining("retention horizon");
        }

        @Test
        @DisplayName("BREAK: a valid 31-day span six months ago is refused, never answered empty")
        void entirelyOutsideRetention() {
            Instant from = daysAgo(180);
            assertThatThrownBy(() -> resolve(from, from.plus(Duration.ofDays(31))))
                    .isInstanceOf(InvalidQueryException.class)
                    .hasMessageContaining("retention horizon")
                    .hasMessageContaining("cannot be answered in full");
        }

        @Test
        @DisplayName("BREAK: a span straddling the horizon is refused, not silently truncated")
        void straddlingHorizon() {
            // Starts 40 days ago (gone), ends 10 days ago (held). Answering the held part and
            // presenting it as the whole range is the quiet version of a wrong answer.
            assertThatThrownBy(() -> resolve(daysAgo(40), daysAgo(10)))
                    .isInstanceOf(InvalidQueryException.class)
                    .hasMessageContaining("retention horizon");
        }

        @Test
        @DisplayName("BREAK: the span rule is applied before the horizon rule, so a 60-day range "
                + "a year ago is told about its length first")
        void spanCheckedBeforeHorizon() {
            Instant from = daysAgo(365);
            assertThatThrownBy(() -> resolve(from, from.plus(Duration.ofDays(60))))
                    .isInstanceOf(InvalidQueryException.class)
                    .hasMessageContaining("maximum is 31 days");
        }
    }

    @Nested
    @DisplayName("the window is half-open")
    class HalfOpen {

        @Test
        @DisplayName("adjacent windows partition time rather than overlapping at the boundary")
        void adjacentWindowsDoNotOverlap() {
            Instant midnight = Instant.parse("2026-12-18T00:00:00Z");
            QueryRange earlier = resolve(midnight.minus(Duration.ofDays(1)), midnight);
            QueryRange later = resolve(midnight, midnight.plus(Duration.ofDays(1)));

            // The contract the SQL implements: >= from AND < to. A reading at exactly midnight
            // belongs to `later` alone, so a day-by-day chart cannot double-count it.
            assertThat(earlier.to()).isEqualTo(later.from());
        }
    }

    @Nested
    @DisplayName("ranges reaching into the future")
    class FutureBounds {

        @Test
        @DisplayName("a `to` slightly in the future is accepted rather than clamped")
        void futureToAccepted() {
            // A client computing 'end of today' in Irish local time is legitimately a few hours
            // ahead of us. Refusing that would be hostile, and clamping it would shrink the span
            // below the one-day minimum and turn a good request into a 400. The response echoes
            // the window it answered, so nothing is hidden: the future part simply holds no rows.
            QueryRange range = resolve(NOW.minus(Duration.ofDays(1)), NOW.plus(Duration.ofHours(6)));
            assertThat(range.to()).isEqualTo(NOW.plus(Duration.ofHours(6)));
        }
    }
}
