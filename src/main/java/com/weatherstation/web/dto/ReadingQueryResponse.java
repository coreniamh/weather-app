package com.weatherstation.web.dto;

import com.weatherstation.domain.Statistic;

import java.time.Instant;
import java.util.List;

/**
 * A query answer, carrying the window it actually answered.
 *
 * <p>{@code from} and {@code to} are echoed because most queries do not state them — a request
 * with no range is answered over a trailing 24 hours, and a caller cannot label a chart without
 * knowing which 24 hours. Echoing the resolved window also means the response is self-describing
 * if it is cached or logged.
 */
public record ReadingQueryResponse(Instant from,
                                   Instant to,
                                   Statistic statistic,
                                   List<MetricAggregate> results) {
}
