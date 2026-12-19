package com.weatherstation.service;

import com.weatherstation.domain.SensorStatus;
import com.weatherstation.repository.SensorHealthRepository;
import com.weatherstation.repository.SensorLastSeenRow;
import com.weatherstation.web.dto.SensorHealth;
import com.weatherstation.web.dto.SensorHealthResponse;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Answers "which sensors have stopped reporting?".
 *
 * <p>Computed on demand, with no scheduled job. The original plan had a {@code @Scheduled} task
 * caching the result, and dropped it (DEC-035): the health of 500 sensors is one grouped query, so
 * a cache would exist to avoid work that costs nothing, while adding a background thread whose
 * classic failure — an exception killing the scheduler so every later run silently never happens —
 * is strictly worse than the problem it solves. Asking the question when somebody asks it cannot
 * silently stop working.
 */
@Service
public class SensorHealthService {

    private final SensorHealthRepository healthRepository;
    private final Clock clock;

    public SensorHealthService(SensorHealthRepository healthRepository, Clock clock) {
        this.healthRepository = healthRepository;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public SensorHealthResponse check(boolean includeOk) {
        Instant now = Instant.now(clock).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        List<SensorLastSeenRow> rows = healthRepository.lastSeenPerActiveSensor();

        Map<SensorStatus, Integer> summary = new EnumMap<>(SensorStatus.class);
        for (SensorStatus status : SensorStatus.values()) {
            // Every status present even at zero, so a dashboard binding to summary.DOWN does not
            // have to treat "no key" and "none down" as the same thing.
            summary.put(status, 0);
        }

        List<SensorHealth> reported = new ArrayList<>();
        for (SensorLastSeenRow row : rows) {
            SensorStatus status = SensorStatus.of(row.lastReadingAt(),
                    row.expectedIntervalSeconds(), now);
            summary.merge(status, 1, Integer::sum);

            if (includeOk || status != SensorStatus.OK) {
                reported.add(new SensorHealth(
                        row.sensorId(),
                        row.name(),
                        row.location(),
                        status,
                        row.lastReadingAt(),
                        row.expectedIntervalSeconds(),
                        row.lastReadingAt() == null
                                ? null
                                : Duration.between(row.lastReadingAt(), now).getSeconds()));
            }
        }

        return new SensorHealthResponse(now, summary, reported);
    }

    /** Count of sensors in one status. Used by the gauges, which need a number, not a document. */
    @Transactional(readOnly = true)
    public int count(SensorStatus status) {
        Instant now = Instant.now(clock);
        return (int) healthRepository.lastSeenPerActiveSensor().stream()
                .filter(row -> SensorStatus.of(row.lastReadingAt(),
                        row.expectedIntervalSeconds(), now) == status)
                .count();
    }
}
