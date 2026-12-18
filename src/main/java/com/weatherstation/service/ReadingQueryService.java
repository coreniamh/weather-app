package com.weatherstation.service;

import com.weatherstation.config.WeatherProperties;
import com.weatherstation.domain.MetricType;
import com.weatherstation.domain.Statistic;
import com.weatherstation.repository.MetricAggregateRow;
import com.weatherstation.repository.ReadingAggregateRepository;
import com.weatherstation.repository.SensorRepository;
import com.weatherstation.web.InvalidQueryException;
import com.weatherstation.web.UnknownSensorException;
import com.weatherstation.web.dto.MetricAggregate;
import com.weatherstation.web.dto.ReadingQueryResponse;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Answers aggregate queries, or refuses them with a reason.
 *
 * <p>The governing rule of this class: <b>an empty result set must mean exactly one thing.</b>
 * Every way a query could come back empty for a reason other than "no readings in that window" is
 * turned into an error instead — an unknown sensor is a 404, a range outside retention is a 400,
 * an unparseable metric or statistic is a 400. What is left, an empty {@code results} array, can
 * then only mean the sensors really did report nothing, and a UI can say so without lying.
 */
@Service
public class ReadingQueryService {

    private final ReadingAggregateRepository aggregateRepository;
    private final SensorRepository sensorRepository;
    private final WeatherProperties properties;
    private final Clock clock;

    public ReadingQueryService(ReadingAggregateRepository aggregateRepository,
                               SensorRepository sensorRepository,
                               WeatherProperties properties,
                               Clock clock) {
        this.aggregateRepository = aggregateRepository;
        this.sensorRepository = sensorRepository;
        this.properties = properties;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public ReadingQueryResponse query(List<String> rawSensorIds,
                                      List<String> rawMetrics,
                                      String rawStatistic,
                                      Instant from,
                                      Instant to) {

        Statistic statistic = resolveStatistic(rawStatistic);
        Set<MetricType> metrics = resolveMetrics(rawMetrics);
        Set<String> sensorIds = resolveSensorIds(rawSensorIds);
        QueryRange range = QueryRange.resolve(from, to, Instant.now(clock), properties);

        List<MetricAggregateRow> rows =
                aggregateRepository.aggregate(range, statistic, metrics, sensorIds);

        List<MetricAggregate> results = new ArrayList<>(rows.size());
        for (MetricAggregateRow row : rows) {
            results.add(new MetricAggregate(
                    row.sensorId(),
                    row.metric(),
                    statistic,
                    row.value(),
                    row.metric().unit(),
                    row.sampleCount()));
        }

        return new ReadingQueryResponse(range.from(), range.to(), statistic, results);
    }

    private Statistic resolveStatistic(String raw) {
        if (raw == null || raw.isBlank()) {
            return Statistic.DEFAULT;
        }
        return Statistic.parse(raw).orElseThrow(() -> new InvalidQueryException(
                "Unknown statistic",
                ("'%s' is not a statistic this service computes. Valid values are %s. The default "
                        + "is %s.").formatted(raw, Statistic.validValues(), Statistic.DEFAULT)));
    }

    /**
     * An omitted or blank {@code metrics} parameter means every metric. An explicit but
     * unrecognised one is an error, not a silent omission: dropping it would answer a narrower
     * question than the one asked, and label the answer as if it were the question.
     */
    private Set<MetricType> resolveMetrics(List<String> raw) {
        List<String> supplied = nonBlank(raw);
        if (supplied.isEmpty()) {
            return EnumSet.allOf(MetricType.class);
        }
        Set<MetricType> metrics = EnumSet.noneOf(MetricType.class);
        for (String candidate : supplied) {
            metrics.add(MetricType.parse(candidate).orElseThrow(() -> new InvalidQueryException(
                    "Unknown metric",
                    "'%s' is not a metric this service records. Valid values are %s."
                            .formatted(candidate, validMetrics()))));
        }
        return metrics;
    }

    /**
     * Checks requested sensors exist before querying. One lookup for the whole list, and the
     * response names every unknown id rather than only the first — a client fixing a
     * configuration file wants the full list, not one round trip per typo.
     */
    private Set<String> resolveSensorIds(List<String> raw) {
        Set<String> supplied = new LinkedHashSet<>(nonBlank(raw));
        if (supplied.isEmpty()) {
            return Set.of();
        }
        Set<String> known = new LinkedHashSet<>();
        sensorRepository.findAllByExternalIdIn(supplied)
                .forEach(sensor -> known.add(sensor.getExternalId()));

        List<String> unknown = supplied.stream().filter(id -> !known.contains(id)).toList();
        if (!unknown.isEmpty()) {
            throw new UnknownSensorException(unknown);
        }
        return supplied;
    }

    /** Trims, drops blanks and de-duplicates. {@code ?sensorIds=} alone means "not supplied". */
    private static List<String> nonBlank(Collection<String> raw) {
        if (raw == null) {
            return List.of();
        }
        return raw.stream()
                .filter(value -> value != null && !value.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
    }

    private static String validMetrics() {
        StringBuilder names = new StringBuilder();
        for (MetricType metric : MetricType.values()) {
            if (!names.isEmpty()) {
                names.append(", ");
            }
            names.append(metric.name());
        }
        return names.toString();
    }
}
