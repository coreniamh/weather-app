package com.weatherstation.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * Configuration for query limits, data retention and ingestion guards.
 *
 * <p>The retention horizon is <em>derived</em> from the maximum query span rather than
 * configured independently (DEC-012). Two separately configured numbers drift, and the day they
 * do, the service silently stops answering ranges it claims to support. Here that is not merely
 * validated at startup — it is unrepresentable, because there is no retention-days setter to
 * contradict.
 */
@Validated
@ConfigurationProperties(prefix = "weather")
public record WeatherProperties(@Valid Query query, @Valid Retention retention, @Valid Ingest ingest) {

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

    public record Ingest(
            /** Largest accepted batch. Beyond this the client must split the dump (OI-01). */
            @Min(1) int maxBatchSize,
            /**
             * Largest accepted request body. Guards the JSON parser, which would otherwise
             * happily materialise an arbitrarily large array before any batch-size check runs.
             */
            @Min(1024) long maxRequestBytes,
            /**
             * How far ahead of our clock a sensor's timestamp may be before it is rejected.
             * Sensor clocks drift; a small tolerance accepts that without accepting a reading
             * dated next year.
             */
            Duration clockSkewTolerance) {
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
