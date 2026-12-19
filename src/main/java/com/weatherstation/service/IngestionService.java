package com.weatherstation.service;

import com.weatherstation.config.WeatherProperties;
import com.weatherstation.domain.MetricType;
import com.weatherstation.domain.RejectionReason;
import com.weatherstation.domain.Sensor;
import com.weatherstation.repository.ReadingRow;
import com.weatherstation.repository.ReadingUpsertRepository;
import com.weatherstation.repository.SensorRepository;
import com.weatherstation.repository.UpsertOutcome;
import com.weatherstation.web.dto.IngestResponse;
import com.weatherstation.web.dto.ReadingBundleRequest;
import com.weatherstation.web.dto.RejectedReading;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Turns submitted bundles into stored readings.
 *
 * <p>The whole request is validated before any of it is written, so one bad bundle in a backfill
 * cannot roll back the good ones: nothing invalid reaches SQL, and the survivors go in as one
 * batched statement. A pre-validated row the database then rejects would mean validation and
 * schema disagree -- a systemic bug, where failing loudly beats partial success.
 */
@Service
public class IngestionService {

    private static final Logger log = LoggerFactory.getLogger(IngestionService.class);

    private final SensorRepository sensorRepository;
    private final ReadingUpsertRepository upsertRepository;
    private final WeatherProperties properties;
    private final Clock clock;
    private final MeterRegistry meterRegistry;

    public IngestionService(SensorRepository sensorRepository,
                            ReadingUpsertRepository upsertRepository,
                            WeatherProperties properties,
                            Clock clock,
                            MeterRegistry meterRegistry) {
        this.sensorRepository = sensorRepository;
        this.upsertRepository = upsertRepository;
        this.properties = properties;
        this.clock = clock;
        this.meterRegistry = meterRegistry;
    }

    @Transactional
    public IngestResponse ingest(List<ReadingBundleRequest> bundles) {
        Instant now = Instant.now(clock);
        Duration skew = properties.ingest().clockSkewTolerance();
        Instant latestAcceptable = now.plus(skew);
        Instant earliestAcceptable = now.minus(properties.retentionWindow());

        Map<String, Sensor> fleet = resolveSensors(bundles);

        List<PendingRow> pending = new ArrayList<>();
        List<RejectedReading> rejected = new ArrayList<>();

        for (int index = 0; index < bundles.size(); index++) {
            validateBundle(bundles.get(index), index, fleet,
                    latestAcceptable, earliestAcceptable, pending, rejected);
        }

        List<ReadingRow> rows = withoutContradictions(pending, rejected);

        UpsertOutcome outcome = rows.isEmpty() ? UpsertOutcome.EMPTY : upsertRepository.upsertAll(rows);

        record(outcome, rejected);
        return IngestResponse.of(outcome.inserted(), outcome.duplicates(), rejected,
                properties.ingest().maxReportedRejections());
    }

    /** One lookup for the whole request: a 1000-bundle backfill asks about at most 500 sensors. */
    private Map<String, Sensor> resolveSensors(List<ReadingBundleRequest> bundles) {
        Set<String> externalIds = bundles.stream()
                .map(ReadingBundleRequest::sensorId)
                .filter(id -> id != null && !id.isBlank())
                .collect(Collectors.toCollection(LinkedHashSet::new));

        if (externalIds.isEmpty()) {
            return Map.of();
        }
        return sensorRepository.findAllByExternalIdIn(externalIds).stream()
                .collect(Collectors.toMap(Sensor::getExternalId, Function.identity(),
                        (a, b) -> a, HashMap::new));
    }

    private void validateBundle(ReadingBundleRequest bundle,
                                int index,
                                Map<String, Sensor> fleet,
                                Instant latestAcceptable,
                                Instant earliestAcceptable,
                                List<PendingRow> rows,
                                List<RejectedReading> rejected) {

        Sensor sensor = fleet.get(bundle.sensorId());
        if (sensor == null) {
            rejected.add(new RejectedReading(index, bundle.sensorId(), null,
                    RejectionReason.UNKNOWN_SENSOR,
                    "sensor is not registered; sensors are provisioned, not created on first reading"));
            return;
        }

        Instant recordedAt = bundle.recordedAt();
        if (recordedAt.isAfter(latestAcceptable)) {
            rejected.add(new RejectedReading(index, bundle.sensorId(), null,
                    RejectionReason.TIMESTAMP_IN_FUTURE,
                    "recordedAt is further ahead than the permitted clock skew of "
                            + properties.ingest().clockSkewTolerance()));
            return;
        }
        if (recordedAt.isBefore(earliestAcceptable)) {
            rejected.add(new RejectedReading(index, bundle.sensorId(), null,
                    RejectionReason.OUTSIDE_RETENTION_WINDOW,
                    "recordedAt is older than the " + properties.retentionDays()
                            + "-day retention window, so no query could ever return it"));
            return;
        }

        if (bundle.metrics().size() > properties.ingest().maxMetricsPerBundle()) {
            // The byte cap bounds what the parser allocates; this bounds everything after it.
            // Without it, 20,000 unknown keys turned a 0.5 MB request into a 3.8 MB response.
            rejected.add(new RejectedReading(index, bundle.sensorId(), null,
                    RejectionReason.TOO_MANY_METRICS,
                    "bundle carries %d metric keys; the maximum is %d. An all-in-one station "
                            .formatted(bundle.metrics().size(),
                                    properties.ingest().maxMetricsPerBundle())
                            + "reports at most " + MetricType.values().length + " metrics."));
            return;
        }

        Set<String> contradictory = contradictoryMetricKeys(bundle.metrics().keySet());

        bundle.metrics().forEach((name, value) -> {
            if (contradictory.contains(name)) {
                rejected.add(new RejectedReading(index, bundle.sensorId(), abbreviate(name),
                        RejectionReason.DUPLICATE_METRIC,
                        "this bundle names the same metric under more than one spelling; both "
                                + "values are rejected because there is no basis for choosing "
                                + "between two contradictory readings for one instant"));
                return;
            }
            validateMetric(name, value, bundle, index, sensor, recordedAt, rows, rejected);
        });
    }

    /**
     * Raw keys of any metric this bundle names more than once. Parsing is case-insensitive, so
     * two JSON keys can denote one metric -- which Jackson's duplicate detection cannot see,
     * comparing keys before they are parsed.
     */
    private Set<String> contradictoryMetricKeys(Set<String> rawKeys) {
        Map<MetricType, List<String>> byMetric = new LinkedHashMap<>();
        for (String name : rawKeys) {
            MetricType.parse(name).ifPresent(metric ->
                    byMetric.computeIfAbsent(metric, key -> new ArrayList<>()).add(name));
        }
        Set<String> contradictory = new LinkedHashSet<>();
        byMetric.values().stream()
                .filter(names -> names.size() > 1)
                .forEach(contradictory::addAll);
        return contradictory;
    }

    /** Caps an echoed key: it comes from the request and can be as long as the body allows. */
    private static String abbreviate(String name) {
        return name.length() <= 64 ? name : name.substring(0, 61) + "...";
    }

    private void validateMetric(String name,
                                Double value,
                                ReadingBundleRequest bundle,
                                int index,
                                Sensor sensor,
                                Instant recordedAt,
                                List<PendingRow> rows,
                                List<RejectedReading> rejected) {

        Optional<MetricType> parsed = MetricType.parse(name);
        if (parsed.isEmpty()) {
            rejected.add(new RejectedReading(index, bundle.sensorId(), abbreviate(name),
                    RejectionReason.UNKNOWN_METRIC,
                    "unknown metric; expected one of " + List.of(MetricType.values())));
            return;
        }
        MetricType metric = parsed.get();

        if (value == null) {
            rejected.add(new RejectedReading(index, bundle.sensorId(), name,
                    RejectionReason.VALUE_MISSING, "value must not be null"));
            return;
        }
        if (!Double.isFinite(value)) {
            // Separated from the range check so the counter distinguishes a sensor reporting
            // nonsense from a sensor reporting a plausible-but-wrong number.
            rejected.add(new RejectedReading(index, bundle.sensorId(), name,
                    RejectionReason.VALUE_NOT_FINITE, metric.rejectionReason(value)));
            return;
        }
        if (!metric.accepts(value)) {
            rejected.add(new RejectedReading(index, bundle.sensorId(), name,
                    RejectionReason.VALUE_OUT_OF_RANGE, metric.rejectionReason(value)));
            return;
        }

        rows.add(new PendingRow(index, bundle.sensorId(), name,
                new ReadingRow(sensor.getId(), metric, value, recordedAt)));
    }

    /** A validated row plus its bundle index, which a {@link ReadingRow} does not carry. */
    private record PendingRow(int index, String sensorId, String metricName, ReadingRow row) {

        /** The deduplication key: exactly the columns the unique index covers. */
        List<Object> key() {
            return List.of(row.sensorId(), row.metric(), row.recordedAt());
        }
    }

    /**
     * Drops rows that disagree with another row in the same request about the same reading.
     * Otherwise {@code ON CONFLICT DO NOTHING} absorbs the second and a real reading is destroyed
     * and reported as an idempotent replay. Identical values stay ordinary duplicates, since
     * resending is how a backfill resumes.
     */
    private List<ReadingRow> withoutContradictions(List<PendingRow> pending,
                                                   List<RejectedReading> rejected) {

        Map<List<Object>, List<PendingRow>> byKey = pending.stream()
                .collect(Collectors.groupingBy(PendingRow::key, LinkedHashMap::new,
                        Collectors.toList()));

        Set<List<Object>> contradictory = new LinkedHashSet<>();
        for (Map.Entry<List<Object>, List<PendingRow>> group : byKey.entrySet()) {
            if (group.getValue().size() < 2) {
                continue;
            }
            double first = group.getValue().getFirst().row().value();
            // Primitive comparison, so -0.0 and 0.0 are the same measurement, not a conflict.
            boolean allAgree = group.getValue().stream()
                    .allMatch(candidate -> candidate.row().value() == first);
            if (!allAgree) {
                contradictory.add(group.getKey());
            }
        }

        if (contradictory.isEmpty()) {
            return pending.stream().map(PendingRow::row).toList();
        }

        List<ReadingRow> kept = new ArrayList<>(pending.size());
        for (PendingRow candidate : pending) {
            if (contradictory.contains(candidate.key())) {
                rejected.add(new RejectedReading(candidate.index(), candidate.sensorId(),
                        candidate.metricName(), RejectionReason.CONTRADICTORY_VALUE,
                        ("this request submits %s for %s at %s more than once with different "
                                + "values; all of them are rejected because choosing between them "
                                + "would make the stored reading depend on their order in the "
                                + "request")
                                .formatted(candidate.row().metric(), candidate.sensorId(),
                                        candidate.row().recordedAt())));
                continue;
            }
            kept.add(candidate.row());
        }
        return kept;
    }

    private void record(UpsertOutcome outcome, List<RejectedReading> rejected) {
        if (outcome.inserted() > 0) {
            counter("weather.readings.accepted").increment(outcome.inserted());
        }
        if (outcome.duplicates() > 0) {
            counter("weather.readings.duplicates").increment(outcome.duplicates());
        }
        for (RejectedReading rejection : rejected) {
            Counter.builder("weather.readings.rejected")
                    .description("Metric values refused at ingestion, by cause")
                    .tag("reason", rejection.reason().name())
                    .register(meterRegistry)
                    .increment();
        }
        if (!rejected.isEmpty()) {
            // At WARN with the reasons, because a rising rejection rate is a sensor fault
            // somebody needs to act on, not a client bug that will fix itself.
            log.warn("Rejected {} metric value(s) during ingestion: {}",
                    rejected.size(),
                    rejected.stream()
                            .collect(Collectors.groupingBy(RejectedReading::reason, Collectors.counting())));
        }
    }

    private Counter counter(String name) {
        return Counter.builder(name).register(meterRegistry);
    }
}
