package com.weatherstation.web.dto;

import com.weatherstation.domain.SensorStatus;

import java.time.Instant;

/**
 * One sensor's health.
 *
 * <p>{@code secondsSinceLastReading} and {@code lastReadingAt} are omitted entirely for a sensor
 * that has never reported — they are null, and this service is configured to drop null properties.
 * What matters is that neither is 0 or a sentinel: zero would read as "reported just now", which
 * is the opposite of the truth. An absent field makes a client handle the case; a zero lets it
 * skip handling it and be wrong.
 */
public record SensorHealth(String sensorId,
                           String name,
                           String location,
                           SensorStatus status,
                           Instant lastReadingAt,
                           int expectedIntervalSeconds,
                           Long secondsSinceLastReading) {
}
