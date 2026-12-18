package com.weatherstation.repository;

import com.weatherstation.domain.MetricType;

import java.time.Instant;

/**
 * A single row bound for insertion: already resolved to a sensor's surrogate key and a validated
 * metric, so nothing reaching SQL is still in its untrusted form.
 */
public record ReadingRow(long sensorId, MetricType metric, double value, Instant recordedAt) {
}
