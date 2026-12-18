package com.weatherstation.repository;

import com.weatherstation.domain.MetricType;

/** One group from the aggregate query: a sensor, a metric, the statistic and how many readings. */
public record MetricAggregateRow(String sensorId, MetricType metric, double value, long sampleCount) {
}
