package com.weatherstation.service;

import com.weatherstation.config.WeatherProperties;
import com.weatherstation.web.InvalidQueryException;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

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

        // Every bound is truncated to the second, supplied ones included. Echoing nanoseconds
        // gave every default query a unique window, so no two could be compared or cached -- and
        // a supplied bound carrying millis made the commonest query of all, a client's own
        // "now minus 24 hours", land a fraction under the minimum span and be refused.
        Instant now = clockReading.truncatedTo(ChronoUnit.SECONDS);
        Instant toBound = truncate(requestedTo);
        Instant fromBound = truncate(requestedFrom);

        // "Latest data" is a trailing 24 hours; a half-supplied range is completed, not refused.
        Instant to = toBound != null ? toBound : now;
        Instant from = fromBound != null ? fromBound : to.minus(properties.minQuerySpan());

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

    private static Instant truncate(Instant bound) {
        return bound == null ? null : bound.truncatedTo(ChronoUnit.SECONDS);
    }

    /**
     * {@code Duration.toString} renders a day as {@code PT24H}, which no caller wants to read.
     *
     * <p>Zero components are dropped and non-zero ones are never hidden: rounding 31 days and one
     * second down to "31 day(s) 0 hour(s)" produced a message that stated the span equalled the
     * maximum and then refused it.
     */
    private static String describe(Duration span) {
        List<String> parts = new ArrayList<>(4);
        if (span.toHours() < 48) {
            append(parts, span.toMinutes(), "minute");
        } else {
            append(parts, span.toDays(), "day");
            append(parts, span.toHoursPart(), "hour");
            append(parts, span.toMinutesPart(), "minute");
        }
        append(parts, span.toSecondsPart(), "second");
        return parts.isEmpty() ? "0 second(s)" : String.join(" ", parts);
    }

    private static void append(List<String> parts, long amount, String unit) {
        if (amount != 0) {
            parts.add(amount + " " + unit + "(s)");
        }
    }
}
