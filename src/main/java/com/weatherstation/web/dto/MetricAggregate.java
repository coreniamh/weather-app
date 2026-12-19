package com.weatherstation.web.dto;

import com.weatherstation.domain.MetricType;
import com.weatherstation.domain.Statistic;

/**
 * One row of a query answer. {@code sampleCount} is how a caller tells a confident average from
 * one over three readings: a 5-minute sensor should contribute 288 a day, so a count of 12 says
 * it was down for most of the window even though the average looks ordinary.
 */
public record MetricAggregate(String sensorId,
                              MetricType metric,
                              Statistic statistic,
                              double value,
                              MetricType.Unit unit,
                              long sampleCount) {
}
