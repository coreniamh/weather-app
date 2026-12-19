package com.weatherstation.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * Query limits, retention and ingestion guards. Retention is derived from the maximum query span
 * rather than configured separately: two numbers drift, and the day they do the service stops
 * answering ranges it claims to support. There is no retention-days setter.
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
            /** Largest accepted batch. Beyond this the client must split the dump. */
            @Min(1) int maxBatchSize,
            /** Largest accepted body: the batch cap is checked only after Jackson has built the array. */
            @Min(1024) long maxRequestBytes,
            /**
             * How far ahead of our clock a sensor's timestamp may be: clocks drift, but a reading
             * dated next year is not drift. {@code @NotNull} so a blank value fails at startup.
             */
            @NotNull Duration clockSkewTolerance,

            /**
             * Largest number of metric keys in one bundle. The byte cap bounds what the parser
             * allocates; this bounds the validation loop, rejection list and response.
             */
            @Min(1) int maxMetricsPerBundle,

            /**
             * Largest number of rejections echoed back; {@code rejectedCount} stays truthful when
             * the list truncates. A client fixing a feed needs examples, not twenty thousand.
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
