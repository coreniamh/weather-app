package com.weatherstation.domain;

/**
 * Why a single metric value was not stored. A closed set rather than free text: it is the tag on
 * the rejection counter, so an operator sees which failure is rising, and it gives clients
 * something stable to branch on.
 */
public enum RejectionReason {

    /** The sensor id is not in the fleet. Sensors are pre-registered. */
    UNKNOWN_SENSOR,

    /** The metric name is not one this service records. */
    UNKNOWN_METRIC,

    /** Outside the plausible range for that metric — almost always a sensor fault. */
    VALUE_OUT_OF_RANGE,

    /** NaN or an infinity. Would poison every aggregate over the range. */
    VALUE_NOT_FINITE,

    /** Dated further ahead than clock skew can explain. */
    TIMESTAMP_IN_FUTURE,

    /** Older than the retention horizon, so no legal query could ever return it. */
    OUTSIDE_RETENTION_WINDOW,

    /** A null value where a number was required. */
    VALUE_MISSING,

    /**
     * One bundle named the same metric twice. Strict JSON duplicate detection compares raw keys
     * and metric names parse case-insensitively, so two spellings pass that guard and collide
     * after normalisation. Both values are rejected.
     */
    DUPLICATE_METRIC,

    /** A bundle carried more metric keys than a weather station could plausibly report. */
    TOO_MANY_METRICS,

    /**
     * Two bundles in one request disagreeing about the same reading, as against
     * {@link #DUPLICATE_METRIC} within one bundle. Identical values stay an ordinary duplicate.
     */
    CONTRADICTORY_VALUE
}
