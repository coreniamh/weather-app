package com.weatherstation.web.dto;

import com.weatherstation.domain.SensorStatus;

import java.time.Instant;

/**
 * One sensor's health. Both timestamps are absent for a sensor that has never reported — null,
 * and null properties are dropped. Neither is 0: zero would read as "reported just now", letting
 * a client skip the case and be wrong.
 */
public record SensorHealth(String sensorId,
                           String name,
                           String location,
                           SensorStatus status,
                           Instant lastReadingAt,
                           int expectedIntervalSeconds,
                           Long secondsSinceLastReading) {
}
