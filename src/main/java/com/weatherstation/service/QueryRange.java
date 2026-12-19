package com.weatherstation.service;

import com.weatherstation.config.WeatherProperties;
import com.weatherstation.web.InvalidQueryException;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * A validated, half-open query window {@code [from, to)}. A pure value type with no Spring and no
 * database, so defaults, partial bounds, the span and the retention horizon can each be probed a
 * second either side as arithmetic.
 *
 * <p>Half-open so adjacent windows partition time: with a closed upper bound, a UI paging a month
 * day by day counts a midnight reading twice.
 */
public record QueryRange(Instant from, Instant to) {

    /**
     * Resolves the requested window, or explains why it will not be answered. Shape is checked
     * before feasibility, so a 60-day window from a year ago hears about its length first: that
     * is a fault in the request, where the horizon is a fact about what we hold.
     */
    public static QueryRange resolve(Instant requestedFrom,
                                     Instant requestedTo,
                                     Instant clockReading,
                                     WeatherProperties properties) {

        // Truncated before anything derives from it: echoing nanoseconds gave every default
        // query a unique window, so no two could be compared or cached.
        Instant now = clockReading.truncatedTo(ChronoUnit.SECONDS);

        // "Latest data" is a trailing 24 hours; a half-supplied range is completed, not refused.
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

    /** {@code Duration.toString} renders a day as {@code PT24H}, which no caller wants to read. */
    private static String describe(Duration span) {
        long hours = span.toHours();
        if (hours < 48) {
            return span.toMinutes() + " minute(s)";
        }
        return "%d day(s) %d hour(s)".formatted(span.toDays(), hours % 24);
    }
}
