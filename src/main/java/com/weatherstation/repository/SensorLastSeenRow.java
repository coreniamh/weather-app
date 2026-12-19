package com.weatherstation.repository;

import java.time.Instant;

/**
 * A sensor and when it last reported.
 *
 * <p>{@code lastReadingAt} is null for a sensor that has never sent anything — kept as null rather
 * than defaulted, because "never reported" and "reported long ago" are different facts and the
 * caller decides what each means.
 */
public record SensorLastSeenRow(String sensorId,
                                String name,
                                String location,
                                int expectedIntervalSeconds,
                                Instant lastReadingAt) {
}
