package com.weatherstation.web.dto;

import com.weatherstation.domain.Statistic;

import java.time.Instant;
import java.util.List;

/**
 * A query answer, carrying the window it answered. Most queries do not state a range, and a caller
 * cannot label a chart without knowing which 24 hours it got.
 */
public record ReadingQueryResponse(Instant from,
                                   Instant to,
                                   Statistic statistic,
                                   List<MetricAggregate> results) {
}
