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

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;

/*
 * NOTE ON ISOLATION: the tests here mutate the JVM-wide default timezone and restore it in a
 * finally block. That is process-global state, so these tests are correct only while surefire
 * runs serially -- which it does, by default and deliberately. Enabling parallel execution would
 * make any concurrently running test see a timezone it did not set. Flagged rather than fixed:
 * the alternative, a forked JVM per class, costs more than the risk is worth at this size.
 */
/**
 * BREAK: the deduplication key is a timestamp, so anything that quietly alters a timestamp on
 * the way to disk can either merge two genuine readings or split one into two. DEC-010 claims
 * everything is stored and compared in UTC; this proves it rather than trusting it.
 */
class TimestampFidelityTest extends AbstractIntegrationTest {

    @Autowired
    ReadingUpsertRepository upsertRepository;

    @Autowired
    SensorRepository sensorRepository;

    @Autowired
    JdbcTemplate jdbcTemplate;

    private long sensorId;

    @BeforeEach
    void clean() {
        jdbcTemplate.update("DELETE FROM reading");
        sensorId = sensorRepository.findByExternalId("SENSOR-002").orElseThrow().getId();
    }

    @Test
    @DisplayName("an instant round-trips unchanged when the JVM is not in UTC")
    void instantSurvivesNonUtcJvmTimezone() {
        TimeZone original = TimeZone.getDefault();
        Instant recordedAt = Instant.parse("2026-06-15T13:45:30Z");
        try {
            // UTC+14, and on the far side of the date line from UTC: if any layer is silently
            // converting through local time, the stored instant shifts by half a day.
            TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Kiritimati"));

            upsertRepository.upsertAll(
                    List.of(new ReadingRow(sensorId, MetricType.TEMPERATURE, 14.2, recordedAt)));

            OffsetDateTime stored = jdbcTemplate.queryForObject(
                    "SELECT recorded_at FROM reading WHERE sensor_id = ?",
                    OffsetDateTime.class, sensorId);

            assertThat(stored).isNotNull();
            assertThat(stored.toInstant())
                    .as("DEC-010: the absolute instant must be preserved regardless of JVM zone")
                    .isEqualTo(recordedAt);
        } finally {
            TimeZone.setDefault(original);
        }
    }

    @Test
    @DisplayName("a reading sent twice from different JVM timezones is still one reading")
    void sameInstantFromDifferentZonesDeduplicates() {
        TimeZone original = TimeZone.getDefault();
        Instant recordedAt = Instant.parse("2026-06-15T13:45:30Z");
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
            assertThat(upsertRepository.upsertAll(
                    List.of(new ReadingRow(sensorId, MetricType.TEMPERATURE, 14.2, recordedAt))))
                    .isEqualTo(new UpsertOutcome(1, 0));

            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"));
            assertThat(upsertRepository.upsertAll(
                    List.of(new ReadingRow(sensorId, MetricType.TEMPERATURE, 14.2, recordedAt))))
                    .as("same instant, different ambient zone: must still be a duplicate")
                    .isEqualTo(new UpsertOutcome(0, 1));
        } finally {
            TimeZone.setDefault(original);
        }
    }

    @Test
    @DisplayName("BREAK: sub-microsecond instants collide, because TIMESTAMPTZ rounds to microseconds")
    void subMicrosecondPrecisionIsLost() {
        Instant base = Instant.parse("2026-06-15T13:45:30Z");
        Instant plus400ns = base.plusNanos(400);
        Instant plus600ns = base.plusNanos(600);

        assertThat(base).isNotEqualTo(plus400ns);

        upsertRepository.upsertAll(List.of(
                new ReadingRow(sensorId, MetricType.TEMPERATURE, 1.0, base),
                new ReadingRow(sensorId, MetricType.TEMPERATURE, 2.0, plus400ns),
                new ReadingRow(sensorId, MetricType.TEMPERATURE, 3.0, plus600ns)));

        Integer rows = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM reading WHERE sensor_id = ?", Integer.class, sensorId);

        // Characterisation of real behaviour, not an endorsement. PostgreSQL TIMESTAMPTZ holds
        // microseconds and *rounds* rather than truncates, so base and base+400ns collapse to
        // the same stored instant while base+600ns rounds up to a distinct one. Three distinct
        // Instants become two rows.
        //
        // Harmless here: weather sensors report at second or minute granularity, nowhere near
        // sub-microsecond. Recorded as F-05 because it is a silent merge of data the application
        // considered distinct, and anyone reusing this schema for high-frequency data needs to
        // know it before they trust the dedup key.
        assertThat(rows)
                .as("sub-microsecond differences do not survive the round trip")
                .isEqualTo(2);
    }

    @Test
    @DisplayName("microsecond-resolution instants are preserved")
    void microsecondPrecisionIsPreserved() {
        Instant base = Instant.parse("2026-06-15T13:45:30Z");

        upsertRepository.upsertAll(List.of(
                new ReadingRow(sensorId, MetricType.TEMPERATURE, 1.0, base),
                new ReadingRow(sensorId, MetricType.TEMPERATURE, 2.0, base.plusNanos(1_000)),
                new ReadingRow(sensorId, MetricType.TEMPERATURE, 3.0, base.plusNanos(2_000))));

        Integer rows = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM reading WHERE sensor_id = ?", Integer.class, sensorId);
        assertThat(rows)
                .as("one microsecond apart is the finest resolution the dedup key distinguishes")
                .isEqualTo(3);
    }

    @Test
    @DisplayName("received_at comes from the injected clock, independently of recorded_at")
    void receivedAtIsIndependentOfRecordedAt() {
        Instant sixHoursAgo = Instant.now().minusSeconds(6 * 3600);

        upsertRepository.upsertAll(
                List.of(new ReadingRow(sensorId, MetricType.TEMPERATURE, 9.9, sixHoursAgo)));

        Timestamp recorded = jdbcTemplate.queryForObject(
                "SELECT recorded_at FROM reading WHERE sensor_id = ?", Timestamp.class, sensorId);
        Timestamp received = jdbcTemplate.queryForObject(
                "SELECT received_at FROM reading WHERE sensor_id = ?", Timestamp.class, sensorId);

        assertThat(received.toInstant())
                .as("DEC-007: a backfill is recognisable precisely because these differ")
                .isAfter(recorded.toInstant().plusSeconds(5 * 3600));
    }
}
