package com.weatherstation;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.search.Search;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * The observability the operator actually relies on. A rejection counter that is never
 * incremented is indistinguishable from a healthy fleet, so the wiring is asserted rather than
 * assumed.
 */
@AutoConfigureMockMvc
@Import(FixedClockConfig.class)
class IngestionMetricsTest extends AbstractIntegrationTest {

    @Autowired
    MockMvc mockMvc;

    @Autowired
    MeterRegistry meterRegistry;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @BeforeEach
    void clean() {
        jdbcTemplate.update("DELETE FROM reading");
    }

    private double counter(String name, String... tags) {
        Search search = meterRegistry.find(name);
        for (int i = 0; i < tags.length; i += 2) {
            search = search.tag(tags[i], tags[i + 1]);
        }
        return search.counter() == null ? 0.0 : search.counter().count();
    }

    private void submit(String body) throws Exception {
        mockMvc.perform(post("/api/v1/readings")
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    @Test
    @DisplayName("accepted, duplicate and rejected readings are each counted, rejections by cause")
    void countersReflectWhatHappened() throws Exception {
        double acceptedBefore = counter("weather.readings.accepted");
        double duplicatesBefore = counter("weather.readings.duplicates");
        double outOfRangeBefore = counter("weather.readings.rejected", "reason", "VALUE_OUT_OF_RANGE");
        double unknownSensorBefore = counter("weather.readings.rejected", "reason", "UNKNOWN_SENSOR");

        String good = """
                {"sensorId":"SENSOR-004","recordedAt":"2026-12-18T09:00:00Z",
                 "metrics":{"TEMPERATURE":8.4,"HUMIDITY":80.0}}""";

        submit(good);
        submit(good);     // same payload again: two duplicates
        submit("""
                {"sensorId":"SENSOR-004","recordedAt":"2026-12-18T09:05:00Z",
                 "metrics":{"HUMIDITY":150.0}}""");
        submit("""
                {"sensorId":"SENSOR-NOPE","recordedAt":"2026-12-18T09:05:00Z",
                 "metrics":{"TEMPERATURE":8.0}}""");

        assertThat(counter("weather.readings.accepted") - acceptedBefore).isEqualTo(2.0);
        assertThat(counter("weather.readings.duplicates") - duplicatesBefore).isEqualTo(2.0);
        assertThat(counter("weather.readings.rejected", "reason", "VALUE_OUT_OF_RANGE")
                - outOfRangeBefore)
                .as("a sensor reporting implausible values must be distinguishable...")
                .isEqualTo(1.0);
        assertThat(counter("weather.readings.rejected", "reason", "UNKNOWN_SENSOR")
                - unknownSensorBefore)
                .as("...from a client sending a bad identifier")
                .isEqualTo(1.0);
    }
}
