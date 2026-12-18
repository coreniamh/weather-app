package com.weatherstation.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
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
             *
             * <p>{@code @NotNull} because it was the one property here without a constraint: a
             * blank value in YAML binds to null and fails inside the ingest transaction as a 500,
             * which is a startup mistake reported as a runtime fault on the hot path.
             */
            @NotNull Duration clockSkewTolerance,

            /**
             * Largest number of metric keys one bundle may carry.
             *
             * <p>Separate from the byte cap, which bounds what the parser allocates. This bounds
             * everything after parsing: the validation loop, the rejection list and the response.
             * A bundle of 20,000 unknown keys turned a 0.5 MB request into a 3.8 MB response
             * before this existed (F-18). An all-in-one station reports five metrics; the headroom
             * is so that a payload with a typo is still reported key by key rather than refused
             * whole.
             */
            @Min(1) int maxMetricsPerBundle,

            /**
             * Largest number of individual rejections echoed in a response.
             *
             * <p>{@code rejectedCount} stays truthful when the list is truncated — it is the
             * count, not the length of the list. A client fixing a broken feed needs examples, not
             * twenty thousand of them.
             */
            @Min(1) int maxReportedRejections) {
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
