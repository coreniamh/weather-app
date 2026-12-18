package com.weatherstation.service;

import com.weatherstation.config.WeatherProperties;
import com.weatherstation.web.InvalidQueryException;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * A validated, half-open query window {@code [from, to)}.
 *
 * <p>Deliberately a pure value type with no Spring and no database, because every subtle rule in
 * this milestone lives here: the defaults, the partial bounds, the 1-to-31-day span, and the
 * retention horizon. Those are worth testing as arithmetic rather than through HTTP, so the
 * edges can be probed a second either side without standing up a context.
 *
 * <p><b>Half-open by design.</b> A reading exactly at {@code to} belongs to the next window, not
 * this one. A UI paging a month day by day issues windows that meet at midnight; with a closed
 * upper bound, a reading at exactly midnight would be counted in both days, so a column chart of
 * daily rainfall would overstate every boundary reading. Half-open makes adjacent windows a
 * partition.
 */
public record QueryRange(Instant from, Instant to) {

    /**
     * Resolves what the caller asked for into a window the service will answer, or explains why
     * it will not.
     *
     * <p>Order matters and is deliberate. The shape of the request is checked before its
     * feasibility: a 60-day window starting a year ago is first told that 60 days is too long,
     * because that is a fault in the request itself, whereas the retention horizon is a fact
     * about what the service holds. Telling a caller to shorten a span they must also move is
     * less useful than telling them one thing at a time, and the span is the one they control
     * without re-reading the docs.
     */
    public static QueryRange resolve(Instant requestedFrom,
                                     Instant requestedTo,
                                     Instant clockReading,
                                     WeatherProperties properties) {

        // Truncated to the second before anything is derived from it. A clock reads to
        // nanoseconds, and echoing that back gave every default query a window like
        // 2026-12-17T19:57:55.365914052Z -- noise in a chart label, and enough to make two
        // requests a millisecond apart disagree about which window they answered, so no response
        // could ever be cached or compared. The cost is that the newest fraction of a second is
        // excluded, which is below the resolution of any sensor here.
        Instant now = clockReading.truncatedTo(ChronoUnit.SECONDS);

        // A2/A3: the latest data means a trailing 24 hours, and a half-supplied range is
        // completed rather than refused -- `from` only runs to now, `to` only runs back a day.
        Instant to = requestedTo != null ? requestedTo : now;
        Instant from = requestedFrom != null ? requestedFrom
                : to.minus(properties.minQuerySpan());

        if (from.isAfter(to)) {
            throw new InvalidQueryException("Invalid date range",
                    "from (%s) is after to (%s). Supply a range that runs forwards in time."
                            .formatted(from, to));
        }

        Duration span = Duration.between(from, to);
        Duration min = properties.minQuerySpan();
        Duration max = properties.maxQuerySpan();

        if (span.compareTo(min) < 0) {
            throw new InvalidQueryException("Date range too short",
                    ("The range %s to %s spans %s; the minimum is %d day(s), as specified for "
                            + "this service. Shorter windows are not refused because they would "
                            + "be meaningless -- an hour of rainfall is a perfectly sensible "
                            + "question -- but because the supported range is defined as one day "
                            + "to a month. Lowering `weather.query.min-span-days` relaxes it.")
                            .formatted(from, to, describe(span), properties.query().minSpanDays()));
        }
        if (span.compareTo(max) > 0) {
            throw new InvalidQueryException("Date range too long",
                    ("The range %s to %s spans %s; the maximum is %d days.")
                            .formatted(from, to, describe(span), properties.query().maxSpanDays()));
        }

        Instant horizon = now.minus(properties.retentionWindow());
        if (from.isBefore(horizon)) {
            throw new InvalidQueryException("Date range outside retention",
                    ("from (%s) is earlier than the %d-day retention horizon (%s). Readings "
                            + "before the horizon are deleted, so this range cannot be answered "
                            + "in full. It is refused rather than answered from the part still "
                            + "held, because a partial answer returned as a complete one is a "
                            + "wrong answer. Query a range starting at or after the horizon.")
                            .formatted(from, properties.retentionDays(), horizon));
        }

        return new QueryRange(from, to);
    }

    /** Human-readable span, since {@code Duration.toString} renders a day as {@code PT24H}. */
    private static String describe(Duration span) {
        long hours = span.toHours();
        if (hours < 48) {
            return span.toMinutes() + " minute(s)";
        }
        return "%d day(s) %d hour(s)".formatted(span.toDays(), hours % 24);
    }
}
