package com.weatherstation;

import com.weatherstation.domain.Sensor;
import com.weatherstation.repository.SensorRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The seeded fleet and the schema objects the design depends on actually exist. An index that
 * was only ever described in a document is not an index.
 */
class SchemaAndSeedTest extends AbstractIntegrationTest {

    @Autowired
    SensorRepository sensorRepository;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("500 sensors seeded, split 300 fast / 200 daily")
    void fleetIsSeeded() {
        assertThat(sensorRepository.count()).isEqualTo(500);

        Integer fast = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM sensor WHERE expected_interval_seconds = 300", Integer.class);
        Integer daily = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM sensor WHERE expected_interval_seconds = 86400", Integer.class);

        assertThat(fast).as("300 sensors reporting every 5 minutes").isEqualTo(300);
        assertThat(daily).as("200 sensors reporting every 24 hours").isEqualTo(200);
    }

    @Test
    @DisplayName("sensors are addressable by their external id")
    void sensorsAddressableByExternalId() {
        Sensor first = sensorRepository.findByExternalId("SENSOR-001").orElseThrow();
        assertThat(first.getExpectedIntervalSeconds()).isEqualTo(300);
        assertThat(first.isActive()).isTrue();
        assertThat(first.getCreatedAt()).isNotNull();

        Sensor daily = sensorRepository.findByExternalId("SENSOR-500").orElseThrow();
        assertThat(daily.getExpectedIntervalSeconds()).isEqualTo(86400);

        assertThat(sensorRepository.findByExternalId("SENSOR-999")).isEmpty();
    }

    @Test
    @DisplayName("the indexes the query plan depends on exist, with their INCLUDE columns")
    void indexesExist() {
        List<String> definitions = jdbcTemplate.queryForList(
                "SELECT indexdef FROM pg_indexes WHERE tablename = 'reading'", String.class);

        assertThat(definitions)
                .as("dedup and per-sensor aggregate path, in one unique covering index")
                .anyMatch(d -> d.contains("UNIQUE")
                        && d.contains("uq_reading_dedup")
                        && d.contains("sensor_id, metric, recorded_at")
                        && d.contains("INCLUDE (value)"));

        assertThat(definitions)
                .as("all-sensors path, which cannot use a sensor_id-leading index")
                .anyMatch(d -> d.contains("idx_reading_metric_time")
                        && d.contains("metric, recorded_at")
                        && d.contains("INCLUDE (sensor_id, value)"));
    }

    @Test
    @DisplayName("a sensor cannot be given a non-positive reporting interval")
    void intervalMustBePositive() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbcTemplate.update(
                        "INSERT INTO sensor (external_id, expected_interval_seconds) VALUES (?, ?)",
                        "SENSOR-BAD", 0))
                .hasMessageContaining("ck_sensor_interval_positive");
    }
}
