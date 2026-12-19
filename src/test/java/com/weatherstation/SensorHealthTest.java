package com.weatherstation;

import com.weatherstation.domain.SensorStatus;
import com.weatherstation.service.SensorHealthService;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Fleet health against a seeded fleet, with the clock fixed at 2026-12-18T12:00:00Z.
 *
 * <p>No {@code Thread.sleep} anywhere: staleness is a function of a clock, and an injected clock
 * makes "silent for 80 hours" an instant test rather than a slow or flaky one.
 */
@AutoConfigureMockMvc
@Import({FixedClockConfig.class, StatementCountingConfig.class})
class SensorHealthTest extends AbstractIntegrationTest {

    private static final String URL = "/api/v1/sensors/health";

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    SensorHealthService healthService;

    @Autowired
    MeterRegistry meterRegistry;

    @BeforeEach
    void seed() {
        jdbcTemplate.update("DELETE FROM reading");
        jdbcTemplate.update("UPDATE sensor SET active = true");

        // SENSOR-001 is on 300s and reported 4 minutes ago: OK.
        report("SENSOR-001", "2026-12-18T11:56:00Z");
        // SENSOR-002 is on 300s and reported 10 minutes ago: LATE (over 1.5x, under 3x).
        report("SENSOR-002", "2026-12-18T11:50:00Z");
        // SENSOR-003 is on 300s and reported 20 minutes ago: DOWN.
        report("SENSOR-003", "2026-12-18T11:40:00Z");
        // SENSOR-301 is on 86400s and reported 30 hours ago: OK on the same rule.
        report("SENSOR-301", "2026-12-17T06:00:00Z");
        // Every other sensor has never reported, so is DOWN.
    }

    private void report(String sensorId, String recordedAt) {
        jdbcTemplate.update("""
                INSERT INTO reading (sensor_id, metric, value, recorded_at, received_at)
                SELECT id, 'TEMPERATURE', 8.4, ?::timestamptz, now()
                FROM sensor WHERE external_id = ?
                """, recordedAt, sensorId);
    }

    @Test
    @DisplayName("the summary counts every status and the list carries only what needs attention")
    void summaryAndList() throws Exception {
        mockMvc.perform(get(URL))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.checkedAt").value("2026-12-18T12:00:00Z"))
                .andExpect(jsonPath("$.summary.OK").value(2))
                .andExpect(jsonPath("$.summary.LATE").value(1))
                // 500 seeded sensors, 4 of which reported; the other 496 have never reported,
                // plus SENSOR-003 which is genuinely overdue.
                .andExpect(jsonPath("$.summary.DOWN").value(497))
                .andExpect(jsonPath("$.sensors.length()").value(498));
    }

    @Test
    @DisplayName("a sensor reporting on schedule is absent from the list but counted in the summary")
    void healthySensorIsNotListed() throws Exception {
        String body = mockMvc.perform(get(URL)).andReturn().getResponse().getContentAsString();

        assertThat(body).as("the OK sensor").doesNotContain("SENSOR-001");
        assertThat(body).as("the LATE sensor").contains("SENSOR-002");

        // ?includeOk=true is the full fleet view, for a UI that draws every sensor.
        assertThat(mockMvc.perform(get(URL + "?includeOk=true"))
                .andReturn().getResponse().getContentAsString())
                .contains("SENSOR-001");
    }

    @Test
    @DisplayName("the response carries how long each sensor has been silent, and its interval")
    void perSensorDetail() throws Exception {
        mockMvc.perform(get(URL + "?includeOk=true"))
                .andExpect(jsonPath("$.sensors[1].sensorId").value("SENSOR-002"))
                .andExpect(jsonPath("$.sensors[1].status").value("LATE"))
                .andExpect(jsonPath("$.sensors[1].expectedIntervalSeconds").value(300))
                .andExpect(jsonPath("$.sensors[1].secondsSinceLastReading").value(600))
                .andExpect(jsonPath("$.sensors[1].lastReadingAt").value("2026-12-18T11:50:00Z"));
    }

    @Test
    @DisplayName("BREAK: a sensor that has never reported is DOWN, with no silence figure at all")
    void neverReportedSensor() throws Exception {
        mockMvc.perform(get(URL))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sensors[?(@.sensorId == 'SENSOR-500')].status")
                        .value("DOWN"))
                // Absent, because null properties are dropped. The property that matters is that
                // it is not 0 -- zero would read as "reported just now", the opposite of the
                // truth, and would let a client skip handling the case and be wrong.
                .andExpect(jsonPath("$.sensors[?(@.sensorId == 'SENSOR-500')]"
                        + ".secondsSinceLastReading").doesNotExist())
                .andExpect(jsonPath("$.sensors[?(@.sensorId == 'SENSOR-500')].lastReadingAt")
                        .doesNotExist());
    }

    @Test
    @DisplayName("BREAK: an inactive sensor is excluded, so a decommissioned station cannot alert")
    void inactiveSensorExcluded() throws Exception {
        jdbcTemplate.update("UPDATE sensor SET active = false WHERE external_id = 'SENSOR-003'");

        mockMvc.perform(get(URL))
                .andExpect(jsonPath("$.summary.DOWN").value(496));

        assertThat(mockMvc.perform(get(URL)).andReturn().getResponse().getContentAsString())
                .doesNotContain("SENSOR-003");
    }

    @Test
    @DisplayName("BREAK: a backfill of stale readings does not clear a DOWN status")
    void staleBackfillDoesNotClearDown() throws Exception {
        // A sensor that was offline for a week dumps its cache today. received_at is now, but
        // recorded_at is still a week old -- the sensor is talking again, and is still not up to
        // date. Keying off recorded_at is the whole reason the model carries two timestamps.
        jdbcTemplate.update("""
                INSERT INTO reading (sensor_id, metric, value, recorded_at, received_at)
                SELECT id, 'HUMIDITY', 71.0, '2026-12-11T12:00:00Z'::timestamptz, now()
                FROM sensor WHERE external_id = 'SENSOR-004'
                """);

        mockMvc.perform(get(URL))
                .andExpect(jsonPath("$.sensors[?(@.sensorId == 'SENSOR-004')].status")
                        .value("DOWN"));
    }

    @Test
    @DisplayName("BREAK: checking 500 sensors is one statement, not 500")
    void oneStatementForTheWholeFleet() throws Exception {
        StatementCountingConfig.reset();
        mockMvc.perform(get(URL)).andExpect(status().isOk());

        assertThat(StatementCountingConfig.count())
                .as("one LEFT JOIN aggregate over the fleet")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("the gauges report the same counts the endpoint does")
    void gaugesMatchTheEndpoint() {
        assertThat(healthService.count(SensorStatus.OK)).isEqualTo(2);
        assertThat(healthService.count(SensorStatus.LATE)).isEqualTo(1);
        assertThat(healthService.count(SensorStatus.DOWN)).isEqualTo(497);

        // Bound as functions, so a scrape re-evaluates them -- there is no cached state and no
        // scheduled job to fall behind or die (DEC-035).
        assertThat(meterRegistry.get("weather.sensors.down").gauge().value()).isEqualTo(497.0);
        assertThat(meterRegistry.get("weather.sensors.late").gauge().value()).isEqualTo(1.0);
        assertThat(meterRegistry.get("weather.sensors.ok").gauge().value()).isEqualTo(2.0);
    }

    @Test
    @DisplayName("BREAK: a gauge re-reads the fleet rather than serving a value from startup")
    void gaugesAreNotCached() {
        assertThat(meterRegistry.get("weather.sensors.late").gauge().value()).isEqualTo(1.0);

        // Bring the LATE sensor back on schedule and re-read without restarting anything.
        report("SENSOR-002", "2026-12-18T11:58:00Z");

        assertThat(meterRegistry.get("weather.sensors.late").gauge().value())
                .as("a cached gauge would still say 1")
                .isEqualTo(0.0);
    }

    @Test
    @DisplayName("the whole fleet's health is one statement, not one per sensor")
    void healthIsOneStatement() throws Exception {
        StatementCountingConfig.reset();
        mockMvc.perform(get(URL)).andExpect(status().isOk());

        assertThat(StatementCountingConfig.count())
                .as("500 sensors answered by a single lateral query")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("BREAK: a scrape costs one statement per gauge, as the javadoc now claims")
    void eachGaugeCostsOneStatement() {
        StatementCountingConfig.reset();

        meterRegistry.get("weather.sensors.down").gauge().value();
        meterRegistry.get("weather.sensors.late").gauge().value();
        meterRegistry.get("weather.sensors.ok").gauge().value();

        // Micrometer evaluates each gauge's function independently, so three gauges are three
        // queries. The comment on SensorHealthMetrics once claimed one per scrape; this pins the
        // real number so the claim cannot drift from the code again.
        assertThat(StatementCountingConfig.count()).isEqualTo(3);
    }

    @Test
    @DisplayName("health is 200 even when the fleet is broken: bad news is not a failed request")
    void alwaysTwoHundred() throws Exception {
        jdbcTemplate.update("DELETE FROM reading");

        mockMvc.perform(get(URL))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary.DOWN").value(500));
    }
}
