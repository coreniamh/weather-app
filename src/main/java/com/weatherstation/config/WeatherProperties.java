package com.weatherstation.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * Configuration for query limits and data retention.
 *
 * <p>The retention horizon is <em>derived</em> from the maximum query span rather than
 * configured independently (DEC-012). Two separately configured numbers drift, and the day they
 * do, the service silently stops answering ranges it claims to support. Here that is not merely
 * validated at startup — it is unrepresentable, because there is no retention-days setter to
 * contradict.
 */
@Validated
@ConfigurationProperties(prefix = "weather")
public record WeatherProperties(@Valid Query query, @Valid Retention retention) {

    public record Query(
            /** Longest queryable window, from the brief: "between one day and a month" (A4). */
            @Min(1) int maxSpanDays,
            /** Shortest queryable window, from the same requirement. */
            @Min(1) int minSpanDays) {
    }

    public record Retention(
            /** Slack above the max query span: cleanup cadence, late backfill, timezone edges. */
            @Min(0) int bufferDays) {
    }

    /** Readings older than this are unreachable by any legal query, so they may be deleted. */
    public int retentionDays() {
        return query.maxSpanDays() + retention.bufferDays();
    }

    public Duration retentionWindow() {
        return Duration.ofDays(retentionDays());
    }

    public Duration maxQuerySpan() {
        return Duration.ofDays(query.maxSpanDays());
    }

    public Duration minQuerySpan() {
        return Duration.ofDays(query.minSpanDays());
    }
}
