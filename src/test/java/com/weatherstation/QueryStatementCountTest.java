package com.weatherstation;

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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Proves the aggregate query does not degrade into N+1 as the fleet grows.
 *
 * <p>The assertion is not "few statements" but "the same number of statements". An absolute bound
 * would need updating whenever a framework added a round trip, and would quietly stop meaning
 * anything; a query for 500 sensors costing exactly what a query for one costs is the property
 * that actually matters, and it cannot be satisfied by a loop.
 */
@AutoConfigureMockMvc
@Import({FixedClockConfig.class, StatementCountingConfig.class})
class QueryStatementCountTest extends AbstractIntegrationTest {

    private static final String URL = "/api/v1/readings/query";

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @BeforeEach
    void seed() {
        jdbcTemplate.update("DELETE FROM reading");
        for (int sensor = 1; sensor <= 50; sensor++) {
            jdbcTemplate.update("""
                    INSERT INTO reading (sensor_id, metric, value, recorded_at, received_at)
                    SELECT id, 'TEMPERATURE', ?, '2026-12-18T06:00:00Z'::timestamptz, now()
                    FROM sensor WHERE external_id = ?
                    """, 5.0 + sensor, "SENSOR-%03d".formatted(sensor));
        }
    }

    private int statementsFor(String queryString) throws Exception {
        StatementCountingConfig.reset();
        mockMvc.perform(get(URL + queryString)).andExpect(status().isOk());
        return StatementCountingConfig.count();
    }

    @Test
    @DisplayName("BREAK: 500 sensors cost the same number of statements as one")
    void statementCountIsIndependentOfFleetSize() throws Exception {
        int forOne = statementsFor("?sensorIds=SENSOR-001&metrics=TEMPERATURE");

        StringBuilder ids = new StringBuilder();
        for (int sensor = 1; sensor <= 500; sensor++) {
            if (sensor > 1) {
                ids.append(',');
            }
            ids.append("SENSOR-%03d".formatted(sensor));
        }
        int forFiveHundred = statementsFor("?sensorIds=" + ids + "&metrics=TEMPERATURE");

        assertThat(forOne).as("a query must issue a bounded number of statements").isPositive();
        assertThat(forFiveHundred)
                .as("500 sensors must not cost more statements than one; N+1 would make this 500x")
                .isEqualTo(forOne);
    }

    @Test
    @DisplayName("the statement count is accounted for exactly: one existence check, one aggregate")
    void statementCountIsAccountedFor() throws Exception {
        int narrow = statementsFor("?sensorIds=SENSOR-001&metrics=TEMPERATURE");
        int everything = statementsFor("");

        // Two statements when sensor ids are named: one batched existence check, then the
        // aggregate. One when they are not, because there is then nothing to check -- omitting
        // sensorIds means "all sensors", and "all" cannot contain an unknown id.
        assertThat(narrow).as("existence check plus aggregate").isEqualTo(2);
        assertThat(everything).as("aggregate alone").isEqualTo(1);
    }

    @Test
    @DisplayName("BREAK: all five metrics across the whole fleet is one statement, not five")
    void allMetricsIsOneStatement() throws Exception {
        assertThat(statementsFor("?metrics=TEMPERATURE,HUMIDITY,PRESSURE,WIND_SPEED,RAINFALL"))
                .as("metrics are a bound array, not a query each")
                .isEqualTo(1);
    }
}
