package com.weatherstation.domain;

import java.time.Duration;
import java.time.Instant;

/**
 * How a sensor is doing, judged by when it last reported.
 *
 * <p>Thresholds are multiples of each sensor's own interval, not fixed durations, so one rule
 * covers a 5-minute station (DOWN after 15 minutes) and a daily one (DOWN after 72 hours).
 */
public enum SensorStatus {

    /** Reported within 1.5x its expected interval. */
    OK,

    /** Overdue, but not yet long enough to call it a failure. */
    LATE,

    /** Beyond 3x its expected interval, or has never reported at all. */
    DOWN;

    private static final double LATE_MULTIPLIER = 1.5;
    private static final double DOWN_MULTIPLIER = 3.0;

    /**
     * Classifies a sensor from its last reading.
     *
     * @param lastReadingAt newest {@code recorded_at}, or null if it has never reported — which
     *                      is {@code DOWN}, since treating null as OK hides the worst case
     */
    public static SensorStatus of(Instant lastReadingAt, int expectedIntervalSeconds, Instant now) {
        if (lastReadingAt == null) {
            return DOWN;
        }
        long silentSeconds = Duration.between(lastReadingAt, now).getSeconds();
        if (silentSeconds > expectedIntervalSeconds * DOWN_MULTIPLIER) {
            return DOWN;
        }
        if (silentSeconds > expectedIntervalSeconds * LATE_MULTIPLIER) {
            return LATE;
        }
        return OK;
    }
}
