package com.weatherstation.web.dto;

import com.weatherstation.domain.MetricType;
import com.weatherstation.domain.Statistic;

/**
 * One row of a query answer.
 *
 * <p>{@code unit} and {@code sampleCount} are not decoration. A bare number is unusable in a UI
 * without its unit, and {@code sampleCount} is how a caller tells a confident average from one
 * computed over three readings — a sensor on a 5-minute interval should contribute 288 readings a
 * day, so a count of 12 says the sensor was down for most of the window even though the average
 * itself looks perfectly ordinary.
 */
public record MetricAggregate(String sensorId,
                              MetricType metric,
                              Statistic statistic,
                              double value,
                              MetricType.Unit unit,
                              long sampleCount) {
}
