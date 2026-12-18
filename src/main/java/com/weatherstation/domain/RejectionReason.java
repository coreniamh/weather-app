package com.weatherstation.domain;

/**
 * Why a single metric value was not stored.
 *
 * <p>A closed set rather than free text, for two reasons: it is the tag on the rejection
 * counter, so an operator can see *which* failure is rising rather than only that something is
 * failing; and it gives clients something stable to branch on, where a prose message is not.
 */
public enum RejectionReason {

    /** The sensor id is not in the fleet. Sensors are pre-registered (DEC-015). */
    UNKNOWN_SENSOR,

    /** The metric name is not one this service records. */
    UNKNOWN_METRIC,

    /** Outside the plausible range for that metric — almost always a sensor fault. */
    VALUE_OUT_OF_RANGE,

    /** NaN or an infinity. Would poison every aggregate over the range (DEC-017). */
    VALUE_NOT_FINITE,

    /** Dated further ahead than clock skew can explain. */
    TIMESTAMP_IN_FUTURE,

    /** Older than the retention horizon, so no legal query could ever return it (DEC-013). */
    OUTSIDE_RETENTION_WINDOW,

    /** A null value where a number was required. */
    VALUE_MISSING,

    /**
     * One bundle named the same metric more than once.
     *
     * <p>Strict JSON duplicate-key detection (DEC-019) catches {@code {"temperature":8.4,
     * "temperature":22.1}}, but it compares raw keys, and metric names are parsed
     * case-insensitively — so {@code {"TEMPERATURE":8.4,"temperature":22.1}} passed the guard as
     * two distinct keys and collided only once both had been normalised. Both values are
     * rejected, because there is no basis for choosing between two contradictory readings for one
     * instant (DEC-029).
     */
    DUPLICATE_METRIC,

    /** A bundle carried more metric keys than a weather station could plausibly report. */
    TOO_MANY_METRICS,

    /**
     * One request submitted the same sensor, metric and instant more than once with different
     * values.
     *
     * <p>Distinct from {@link #DUPLICATE_METRIC}, which is a single bundle naming a metric twice.
     * This is two bundles disagreeing, and it was the same silent loss one layer out: both rows
     * reached the upsert and the second was absorbed by {@code ON CONFLICT DO NOTHING} (F-25).
     * Identical values across bundles remain an ordinary duplicate — resending a reading is how a
     * backfill is resumed.
     */
    CONTRADICTORY_VALUE
}
