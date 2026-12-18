package com.weatherstation;

import com.weatherstation.domain.MetricType;
import com.weatherstation.repository.ReadingRow;
import com.weatherstation.repository.ReadingUpsertRepository;
import com.weatherstation.repository.SensorRepository;
import com.weatherstation.repository.UpsertOutcome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The persistence behaviour the whole ingestion design rests on.
 */
class ReadingUpsertRepositoryTest extends AbstractIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-01T10:00:00Z");

    @Autowired
    ReadingUpsertRepository upsertRepository;

    @Autowired
    SensorRepository sensorRepository;

    @Autowired
    JdbcTemplate jdbcTemplate;

    private long sensorId;

    @BeforeEach
    void cleanReadings() {
        jdbcTemplate.update("DELETE FROM reading");
        sensorId = sensorRepository.findByExternalId("SENSOR-001").orElseThrow().getId();
    }

    private int rowCount() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM reading", Integer.class);
    }

    @Test
    @DisplayName("a reading round-trips")
    void insertAndReadBack() {
        UpsertOutcome outcome = upsertRepository.upsertAll(
                List.of(new ReadingRow(sensorId, MetricType.TEMPERATURE, 8.4, T0)));

        assertThat(outcome.inserted()).isEqualTo(1);
        assertThat(outcome.duplicates()).isZero();

        Double stored = jdbcTemplate.queryForObject(
                "SELECT value FROM reading WHERE sensor_id = ? AND metric = ? AND recorded_at = ?",
                Double.class, sensorId, "TEMPERATURE", java.sql.Timestamp.from(T0));
        assertThat(stored).isEqualTo(8.4);
    }

    @Test
    @DisplayName("replaying the same payload is a no-op, not an error")
    void duplicatesAreAbsorbed() {
        List<ReadingRow> payload = List.of(
                new ReadingRow(sensorId, MetricType.TEMPERATURE, 8.4, T0),
                new ReadingRow(sensorId, MetricType.HUMIDITY, 81.0, T0));

        assertThat(upsertRepository.upsertAll(payload))
                .isEqualTo(new UpsertOutcome(2, 0));
        assertThat(upsertRepository.upsertAll(payload))
                .as("a sensor retrying must not be punished for it")
                .isEqualTo(new UpsertOutcome(0, 2));

        assertThat(rowCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("one bundle yields one row per metric at the same instant")
    void sameInstantDifferentMetricsAreNotDuplicates() {
        UpsertOutcome outcome = upsertRepository.upsertAll(List.of(
                new ReadingRow(sensorId, MetricType.TEMPERATURE, 8.4, T0),
                new ReadingRow(sensorId, MetricType.HUMIDITY, 81.0, T0),
                new ReadingRow(sensorId, MetricType.PRESSURE, 1012.3, T0),
                new ReadingRow(sensorId, MetricType.WIND_SPEED, 5.1, T0),
                new ReadingRow(sensorId, MetricType.RAINFALL, 0.2, T0)));

        assertThat(outcome.inserted())
                .as("metric is part of the dedup key precisely so this works")
                .isEqualTo(5);
        assertThat(rowCount()).isEqualTo(5);
    }

    @Test
    @DisplayName("the same value at different instants is two real readings, not a duplicate")
    void sameValueDifferentInstantIsNotADuplicate() {
        upsertRepository.upsertAll(List.of(
                new ReadingRow(sensorId, MetricType.TEMPERATURE, 8.4, T0),
                new ReadingRow(sensorId, MetricType.TEMPERATURE, 8.4, T0.plus(5, ChronoUnit.MINUTES))));

        assertThat(rowCount())
                .as("DEC-004: keying dedup on value would have wrongly collapsed these")
                .isEqualTo(2);
    }

    // ---------------------------------------------------------------- break cases

    @Test
    @DisplayName("BREAK: ten threads inserting the same reading produce exactly one row")
    void concurrentDuplicateInsertsAreAbsorbed() throws Exception {
        int threads = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch startGun = new CountDownLatch(1);
        List<Future<UpsertOutcome>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    startGun.await();
                    return upsertRepository.upsertAll(
                            List.of(new ReadingRow(sensorId, MetricType.TEMPERATURE, 8.4, T0)));
                }));
            }
            startGun.countDown();   // release them together, to maximise contention

            int totalInserted = 0;
            for (Future<UpsertOutcome> future : futures) {
                // No exception may escape: a read-then-insert design would throw a
                // DataIntegrityViolationException at whichever thread lost the race.
                totalInserted += future.get(30, TimeUnit.SECONDS).inserted();
            }

            assertThat(totalInserted)
                    .as("exactly one thread may win; the rest must see a clean duplicate")
                    .isEqualTo(1);
            assertThat(rowCount()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("BREAK: NaN is refused by the database, not stored to poison later averages")
    void nanIsRejected() {
        assertThatThrownBy(() -> upsertRepository.upsertAll(
                List.of(new ReadingRow(sensorId, MetricType.TEMPERATURE, Double.NaN, T0))))
                .hasMessageContaining("ck_reading_value_finite");

        assertThat(rowCount()).isZero();
    }

    @Test
    @DisplayName("BREAK: infinities are refused too")
    void infinityIsRejected() {
        assertThatThrownBy(() -> upsertRepository.upsertAll(
                List.of(new ReadingRow(sensorId, MetricType.TEMPERATURE, Double.POSITIVE_INFINITY, T0))))
                .hasMessageContaining("ck_reading_value_finite");

        assertThatThrownBy(() -> upsertRepository.upsertAll(
                List.of(new ReadingRow(sensorId, MetricType.TEMPERATURE, Double.NEGATIVE_INFINITY, T0))))
                .hasMessageContaining("ck_reading_value_finite");

        assertThat(rowCount()).isZero();
    }

    @Test
    @DisplayName("BREAK: a single stored NaN would poison AVG for the whole range")
    void nanWouldPoisonAggregates() {
        // Demonstrates why the constraint above has to exist. Bypasses the guard deliberately to
        // show the consequence of not having it, then proves the guard blocks that path.
        // NOT SAFE UNDER PARALLEL EXECUTION. This mutates the schema of the container every test
        // class shares, and a JVM killed between here and the restore below leaves that database
        // permanently without the constraint. Correct serially, which is how surefire is
        // configured; if parallel execution is ever enabled, this test needs its own container.
        jdbcTemplate.update("ALTER TABLE reading DROP CONSTRAINT ck_reading_value_finite");
        try {
            jdbcTemplate.update(
                    "INSERT INTO reading (sensor_id, metric, value, recorded_at, received_at) "
                    + "VALUES (?, 'TEMPERATURE', 8.4, ?, now()), "
                    + "       (?, 'TEMPERATURE', 'NaN'::float8, ?, now())",
                    sensorId, java.sql.Timestamp.from(T0),
                    sensorId, java.sql.Timestamp.from(T0.plusSeconds(300)));

            Double average = jdbcTemplate.queryForObject(
                    "SELECT avg(value) FROM reading WHERE sensor_id = ?", Double.class, sensorId);

            assertThat(average)
                    .as("one bad reading silently destroys every aggregate over the range")
                    .isNaN();
        } finally {
            jdbcTemplate.update("DELETE FROM reading");
            jdbcTemplate.update(
                    "ALTER TABLE reading ADD CONSTRAINT ck_reading_value_finite CHECK ("
                    + "value <> 'NaN'::float8 AND value <> 'Infinity'::float8 "
                    + "AND value <> '-Infinity'::float8)");
        }
    }

    @Test
    @DisplayName("BREAK: an unknown sensor id is refused by the foreign key")
    void unknownSensorIsRejected() {
        assertThatThrownBy(() -> upsertRepository.upsertAll(
                List.of(new ReadingRow(999_999L, MetricType.TEMPERATURE, 8.4, T0))))
                .hasMessageContaining("fk_reading_sensor");
    }

    @Test
    @DisplayName("BREAK: a timestamp in 2100 is accepted here — this layer has no clock guard")
    void futureTimestampIsAcceptedAtThisLayer() {
        Instant year2100 = Instant.parse("2100-01-01T00:00:00Z");

        UpsertOutcome outcome = upsertRepository.upsertAll(
                List.of(new ReadingRow(sensorId, MetricType.TEMPERATURE, 8.4, year2100)));

        // Characterisation, not approval. Persistence deliberately holds no opinion about the
        // clock; rejecting future timestamps is the ingestion layer's job and arrives in M2.
        // Recorded as finding F-04 so the gap is visible rather than assumed covered.
        assertThat(outcome.inserted()).isEqualTo(1);
    }

    @Test
    @DisplayName("an empty batch does no work and reports nothing")
    void emptyBatchIsSafe() {
        assertThat(upsertRepository.upsertAll(List.of())).isEqualTo(UpsertOutcome.EMPTY);
        assertThat(upsertRepository.upsertAll(null)).isEqualTo(UpsertOutcome.EMPTY);
        assertThat(rowCount()).isZero();
    }
}
