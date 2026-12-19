package com.weatherstation;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The query API, against a hand-built dataset with arithmetic worked out by hand.
 *
 * <p>Expectations here are deliberately literal — {@code 8.53}, not {@code avg(values)}. A test
 * that recomputes the expected value with the same arithmetic as the code under test agrees with
 * the code by construction and proves nothing about whether either is right.
 *
 * <p>The clock is fixed at 2026-12-18T12:00:00Z, so the default trailing-24-hour window is exactly
 * {@code [2026-12-17T12:00:00Z, 2026-12-18T12:00:00Z)} and every boundary below is an exact
 * instant rather than something relative to when the suite happens to run.
 */
@AutoConfigureMockMvc
@Import(FixedClockConfig.class)
class ReadingQueryControllerTest extends AbstractIntegrationTest {

    private static final String URL = "/api/v1/readings/query";

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @BeforeEach
    void seedDataset() {
        jdbcTemplate.update("DELETE FROM reading");

        // SENSOR-001 TEMPERATURE, all inside the trailing 24 hours.
        // MIN 8.4 · MAX 8.7 · SUM 25.6 · AVG 8.533... · count 3
        insert("SENSOR-001", "TEMPERATURE", 8.4, "2026-12-17T13:00:00Z");
        insert("SENSOR-001", "TEMPERATURE", 8.5, "2026-12-18T00:00:00Z");
        insert("SENSOR-001", "TEMPERATURE", 8.7, "2026-12-18T11:00:00Z");

        // SENSOR-001 HUMIDITY: AVG 71.0 · count 2
        insert("SENSOR-001", "HUMIDITY", 70.0, "2026-12-18T00:00:00Z");
        insert("SENSOR-001", "HUMIDITY", 72.0, "2026-12-18T11:00:00Z");

        // SENSOR-002 TEMPERATURE: values exactly representable in binary, so a wrong answer here
        // cannot be blamed on floating point. MIN 3.125 · MAX 4.875 · AVG 4.0 · count 2
        insert("SENSOR-002", "TEMPERATURE", 3.125, "2026-12-18T01:00:00Z");
        insert("SENSOR-002", "TEMPERATURE", 4.875, "2026-12-18T02:00:00Z");

        // SENSOR-003: eight days back — outside the default window, inside a 31-day one.
        insert("SENSOR-003", "TEMPERATURE", 1.0, "2026-12-10T12:00:00Z");

        // SENSOR-005: one reading exactly at the window's lower bound and one exactly at its
        // upper bound, to pin the half-open contract.
        insert("SENSOR-005", "TEMPERATURE", 5.0, "2026-12-17T12:00:00Z");
        insert("SENSOR-005", "TEMPERATURE", 6.0, "2026-12-18T12:00:00Z");

        // SENSOR-004 is registered and deliberately has no readings at all.
    }

    private void insert(String sensorId, String metric, double value, String recordedAt) {
        int rows = jdbcTemplate.update("""
                INSERT INTO reading (sensor_id, metric, value, recorded_at, received_at)
                SELECT id, ?, ?, ?::timestamptz, now() FROM sensor WHERE external_id = ?
                """, metric, value, recordedAt, sensorId);
        assertThat(rows).as("seed row for %s", sensorId).isEqualTo(1);
    }

    private ResultActions query(String queryString) throws Exception {
        return mockMvc.perform(get(URL + queryString));
    }

    // ------------------------------------------------------------------ sub-second windows

    @Nested
    @DisplayName("windows finer than a second")
    class SubSecondWindows {

        @Test
        @DisplayName("BREAK: a reading at .500 is returned by a window ending at .600")
        void subSecondUpperBoundIsHonoured() throws Exception {
            insert("SENSOR-006", "TEMPERATURE", 9.0, "2026-12-18T10:00:00.500Z");

            // Truncating a supplied `to` down to the second closed this window at 10:00:00.000
            // and dropped a reading the caller had drawn the window around. Readings are stored
            // at nanosecond resolution, so a query has to be able to address them there.
            query("?sensorIds=SENSOR-006&metrics=TEMPERATURE"
                    + "&from=2026-12-17T10:00:00Z&to=2026-12-18T10:00:00.600Z")
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.results.length()").value(1))
                    .andExpect(jsonPath("$.results[0].sampleCount").value(1));
        }

        @Test
        @DisplayName("the window is still half-open at sub-second resolution")
        void subSecondUpperBoundStaysExclusive() throws Exception {
            insert("SENSOR-006", "TEMPERATURE", 9.0, "2026-12-18T10:00:00.500Z");

            query("?sensorIds=SENSOR-006&metrics=TEMPERATURE"
                    + "&from=2026-12-17T10:00:00Z&to=2026-12-18T10:00:00.500Z")
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.results.length()").value(0));
        }

        @Test
        @DisplayName("a sub-second bound is echoed as sent, not rounded")
        void subSecondBoundsAreEchoedExactly() throws Exception {
            // Truncated, this spans exactly a day, so the day-granularity rule is satisfied
            // while the window itself stays as the caller drew it.
            query("?from=2026-12-17T11:59:59.250Z&to=2026-12-18T11:59:59.750Z")
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.from").value("2026-12-17T11:59:59.250Z"))
                    .andExpect(jsonPath("$.to").value("2026-12-18T11:59:59.750Z"));
        }
    }

    // ------------------------------------------------------------------ happy paths

    @Nested
    @DisplayName("answering queries")
    class HappyPath {

        @Test
        @DisplayName("the brief's own example: average temperature and humidity for one sensor")
        void briefExample() throws Exception {
            query("?sensorIds=SENSOR-001&metrics=TEMPERATURE,HUMIDITY&from=2026-12-11T12:00:00Z")
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.statistic").value("AVG"))
                    .andExpect(jsonPath("$.from").value("2026-12-11T12:00:00Z"))
                    .andExpect(jsonPath("$.to").value("2026-12-18T12:00:00Z"))
                    .andExpect(jsonPath("$.results.length()").value(2))
                    .andExpect(jsonPath("$.results[0].metric").value("HUMIDITY"))
                    .andExpect(jsonPath("$.results[0].value").value(71.0))
                    .andExpect(jsonPath("$.results[0].unit").value("PERCENT"))
                    .andExpect(jsonPath("$.results[0].sampleCount").value(2))
                    .andExpect(jsonPath("$.results[1].metric").value("TEMPERATURE"))
                    .andExpect(jsonPath("$.results[1].value").value(8.53))
                    .andExpect(jsonPath("$.results[1].unit").value("CELSIUS"))
                    .andExpect(jsonPath("$.results[1].sampleCount").value(3));
        }

        @Test
        @DisplayName("MIN, MAX, SUM and AVG each return the hand-calculated number")
        void allFourStatistics() throws Exception {
            String base = "?sensorIds=SENSOR-001&metrics=TEMPERATURE&statistic=";

            query(base + "MIN").andExpect(jsonPath("$.results[0].value").value(8.4));
            query(base + "MAX").andExpect(jsonPath("$.results[0].value").value(8.7));
            query(base + "SUM").andExpect(jsonPath("$.results[0].value").value(25.6));
            query(base + "AVG").andExpect(jsonPath("$.results[0].value").value(8.53));
        }

        @Test
        @DisplayName("an omitted range is exactly the trailing 24 hours")
        void defaultWindow() throws Exception {
            query("?sensorIds=SENSOR-003&metrics=TEMPERATURE")
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.from").value("2026-12-17T12:00:00Z"))
                    .andExpect(jsonPath("$.to").value("2026-12-18T12:00:00Z"))
                    // SENSOR-003's only reading is eight days old, so it falls outside.
                    .andExpect(jsonPath("$.results.length()").value(0));

            query("?sensorIds=SENSOR-003&metrics=TEMPERATURE&from=2026-12-01T12:00:00Z")
                    .andExpect(jsonPath("$.results.length()").value(1))
                    .andExpect(jsonPath("$.results[0].sampleCount").value(1));
        }

        @Test
        @DisplayName("omitting sensorIds and metrics aggregates the whole fleet")
        void allSensorsAllMetrics() throws Exception {
            MvcResult result = query("").andExpect(status().isOk()).andReturn();
            String body = result.getResponse().getContentAsString();

            // Four sensors reported inside the default window: 001 (two metrics), 002, 005.
            assertThat(body).contains("SENSOR-001", "SENSOR-002", "SENSOR-005");
            assertThat(body).as("a registered sensor with no readings").doesNotContain("SENSOR-004");
            assertThat(body).as("a reading outside the window").doesNotContain("SENSOR-003");

            query("").andExpect(jsonPath("$.results.length()").value(4));
        }

        @Test
        @DisplayName("a sensor with no data in range is absent, not present with sampleCount 0")
        void sensorWithNoDataIsAbsent() throws Exception {
            query("?sensorIds=SENSOR-004")
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.results.length()").value(0));
        }

        @Test
        @DisplayName("the window is half-open: a reading at `from` counts, one at `to` does not")
        void halfOpenWindow() throws Exception {
            query("?sensorIds=SENSOR-005&metrics=TEMPERATURE")
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.results.length()").value(1))
                    .andExpect(jsonPath("$.results[0].sampleCount").value(1))
                    // 5.0 is the reading at exactly `from`; 6.0 at exactly `to` is excluded.
                    .andExpect(jsonPath("$.results[0].value").value(5.0));
        }

        @Test
        @DisplayName("MIN and MAX return the stored reading unrounded; AVG and SUM are rounded")
        void roundingAppliesOnlyToComputedStatistics() throws Exception {
            String base = "?sensorIds=SENSOR-002&metrics=TEMPERATURE&statistic=";

            // A measurement the sensor really sent must not be reported as something else.
            query(base + "MIN").andExpect(jsonPath("$.results[0].value").value(3.125));
            query(base + "MAX").andExpect(jsonPath("$.results[0].value").value(4.875));
            query(base + "AVG").andExpect(jsonPath("$.results[0].value").value(4.0));
        }

        @Test
        @DisplayName("exactly 1 day and exactly 31 days are accepted over HTTP")
        void spanBoundsAccepted() throws Exception {
            query("?from=2026-12-17T12:00:00Z&to=2026-12-18T12:00:00Z").andExpect(status().isOk());
            query("?from=2026-11-17T12:00:00Z&to=2026-12-18T12:00:00Z").andExpect(status().isOk());
        }
    }

    // ------------------------------------------------------------------ break cases

    @Nested
    @DisplayName("BREAK: hostile, malformed and edge-case queries")
    class BreakCases {

        @Test
        @DisplayName("a 31-day span six months ago is 400 naming retention, never an empty 200")
        void outsideRetentionIsRefused() throws Exception {
            query("?from=2026-06-01T00:00:00Z&to=2026-07-01T00:00:00Z")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.title").value("Date range outside retention"))
                    .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers
                            .containsString("retention horizon")));
        }

        @Test
        @DisplayName("a span straddling the retention horizon is 400, not silently truncated")
        void straddlingHorizonIsRefused() throws Exception {
            // Starts 40 days back (deleted), ends 10 days back (held).
            query("?from=2026-11-08T12:00:00Z&to=2026-12-08T12:00:00Z")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.title").value("Date range outside retention"));
        }

        @Test
        @DisplayName("a 12-hour span and a 60-day span are both 400")
        void spanRuleEnforced() throws Exception {
            query("?from=2026-12-18T00:00:00Z&to=2026-12-18T12:00:00Z")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.title").value("Date range too short"));

            query("?from=2026-10-19T12:00:00Z&to=2026-12-18T12:00:00Z")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.title").value("Date range too long"));
        }

        @Test
        @DisplayName("from after to is 400")
        void reversedRange() throws Exception {
            query("?from=2026-12-18T00:00:00Z&to=2026-12-10T00:00:00Z")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.title").value("Invalid date range"));
        }

        @Test
        @DisplayName("statistic=MEDIAN is 400 naming the valid values, not a 500")
        void unknownStatistic() throws Exception {
            query("?statistic=MEDIAN")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.title").value("Unknown statistic"))
                    .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers
                            .containsString("MIN, MAX, SUM, AVG")));
        }

        @Test
        @DisplayName("an unrecognised metric is 400, not silently dropped from the filter")
        void unknownMetric() throws Exception {
            query("?metrics=TEMPERATURE,SOIL_PH")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.title").value("Unknown metric"))
                    .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers
                            .containsString("TEMPERATURE, HUMIDITY, PRESSURE")));
        }

        @Test
        @DisplayName("an unknown sensor id is 404, never an empty 200")
        void unknownSensorIs404() throws Exception {
            query("?sensorIds=SENSOR-999")
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.title").value("Unknown sensor"))
                    .andExpect(jsonPath("$.unknownSensorIds[0]").value("SENSOR-999"));
        }

        @Test
        @DisplayName("a mix of known and unknown ids reports every unknown one")
        void allUnknownSensorsReported() throws Exception {
            query("?sensorIds=SENSOR-001,SENSOR-998,SENSOR-999")
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.unknownSensorIds.length()").value(2));
        }

        @Test
        @DisplayName("an empty sensorIds parameter means all sensors, not no sensors")
        void emptySensorIdsMeansAll() throws Exception {
            query("?sensorIds=")
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.results.length()").value(4));
        }

        @Test
        @DisplayName("the same sensor id twice is de-duplicated, not counted twice")
        void duplicateSensorIds() throws Exception {
            query("?sensorIds=SENSOR-001,SENSOR-001&metrics=TEMPERATURE")
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.results.length()").value(1))
                    .andExpect(jsonPath("$.results[0].sampleCount").value(3));
        }

        @Test
        @DisplayName("all 500 sensor ids in one query is answered, not refused or truncated")
        void fiveHundredSensorIds() throws Exception {
            String ids = IntStream.rangeClosed(1, 500)
                    .mapToObj("SENSOR-%03d"::formatted)
                    .collect(Collectors.joining(","));

            query("?sensorIds=" + ids + "&metrics=TEMPERATURE")
                    .andExpect(status().isOk())
                    // 001, 002 and 005 reported temperature inside the default window.
                    .andExpect(jsonPath("$.results.length()").value(3));
        }

        @Test
        @DisplayName("SQL injection through sensorIds is bound as data, and the table survives")
        void injectionThroughSensorIds() throws Exception {
            query("?sensorIds=SENSOR-001';DROP TABLE reading;--")
                    .andExpect(status().isNotFound());

            // The payload was treated as an id to look up, so the table is still there.
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM reading", Integer.class)).isEqualTo(10);
        }

        @Test
        @DisplayName("SQL injection through metrics and statistic is refused before reaching SQL")
        void injectionThroughMetricsAndStatistic() throws Exception {
            query("?metrics=TEMPERATURE';DROP TABLE reading;--")
                    .andExpect(status().isBadRequest());
            query("?statistic=avg(value);DROP TABLE reading;--")
                    .andExpect(status().isBadRequest());

            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM reading", Integer.class)).isEqualTo(10);
        }

        @Test
        @DisplayName("bounds written in different offsets for the same instant agree")
        void equivalentOffsetsAgree() throws Exception {
            // Built with .param() rather than in the URL string: a '+' in a query string means a
            // space, so writing the offset inline would send "2026-12-17T17:30:00 05:30".
            String utc = mockMvc.perform(get(URL)
                            .param("sensorIds", "SENSOR-001")
                            .param("metrics", "TEMPERATURE")
                            .param("from", "2026-12-17T12:00:00Z")
                            .param("to", "2026-12-18T12:00:00Z"))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

            // The same two instants, written in +05:30 and -08:00.
            String offsets = mockMvc.perform(get(URL)
                            .param("sensorIds", "SENSOR-001")
                            .param("metrics", "TEMPERATURE")
                            .param("from", "2026-12-17T17:30:00+05:30")
                            .param("to", "2026-12-18T04:00:00-08:00"))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

            assertThat(offsets).isEqualTo(utc);
        }

        @Test
        @DisplayName("a range spanning Ireland's clock change is a non-event, and this proves it")
        void dstBoundaryIsANonEvent() throws Exception {
            // Irish clocks went back at 2026-10-25T02:00 local. Everything is stored and compared
            // as UTC instants, so the window either side of it is exactly 24 hours of real time
            // and no reading can be duplicated or skipped. Asserted rather than assumed, because
            // "we store UTC" is the kind of claim that is true until someone binds a LocalDateTime.
            insert("SENSOR-010", "TEMPERATURE", 7.0, "2026-10-25T00:30:00Z");
            insert("SENSOR-010", "TEMPERATURE", 9.0, "2026-10-25T01:30:00Z");

            // Both readings sit in the hour that Irish local time repeated.
            query("?sensorIds=SENSOR-010&metrics=TEMPERATURE"
                    + "&from=2026-10-25T00:00:00Z&to=2026-10-26T00:00:00Z")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.title").value("Date range outside retention"));

            // The horizon forbids querying October from a December clock, which is itself the
            // correct answer. The instant arithmetic is pinned directly instead:
            Integer inWindow = jdbcTemplate.queryForObject("""
                    SELECT count(*) FROM reading r JOIN sensor s ON s.id = r.sensor_id
                    WHERE s.external_id = 'SENSOR-010'
                      AND r.recorded_at >= '2026-10-25T00:00:00Z'::timestamptz
                      AND r.recorded_at <  '2026-10-26T00:00:00Z'::timestamptz
                    """, Integer.class);
            assertThat(inWindow).as("both readings, each counted exactly once").isEqualTo(2);
        }

        @Test
        @DisplayName("a malformed timestamp is 400 and leaks no internals")
        void malformedTimestamp() throws Exception {
            MvcResult result = query("?from=not-a-date")
                    .andExpect(status().isBadRequest()).andReturn();

            assertThat(result.getResponse().getContentAsString())
                    .doesNotContain("java.time", "org.springframework", "com.weatherstation",
                            "Exception", "\tat ");
        }

        @Test
        @DisplayName("a timestamp with no offset is refused rather than assumed to be UTC")
        void timestampWithoutOffset() throws Exception {
            query("?from=2026-12-17T12:00:00")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.title").value("Invalid parameter"))
                    .andExpect(jsonPath("$.parameter").value("from"));
        }

        @Test
        @DisplayName("a malformed timestamp says what a valid one looks like, and omits the value")
        void malformedTimestampIsActionable() throws Exception {
            MvcResult result = query("?from=" + "9".repeat(500))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.title").value("Invalid parameter"))
                    .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers
                            .containsString("2026-12-18T10:05:00Z")))
                    .andReturn();

            // The rejected value is attacker-controlled and as long as the URL allows; naming the
            // parameter is useful, echoing 500 characters back is not.
            assertThat(result.getResponse().getContentAsString()).doesNotContain("9".repeat(50));
        }

        @Test
        @DisplayName("SUM over a window with no rows is an empty array, never a null value")
        void sumOverNoRows() throws Exception {
            MvcResult result = query("?sensorIds=SENSOR-004&statistic=SUM")
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.results.length()").value(0))
                    .andReturn();

            assertThat(result.getResponse().getContentAsString()).doesNotContain("null");
        }

        @Test
        @DisplayName("no query response leaks a stack trace, SQL or an internal type name")
        void noInternalsLeak() throws Exception {
            String[] hostile = {
                    "?statistic=MEDIAN",
                    "?metrics=NOPE",
                    "?sensorIds=SENSOR-999",
                    "?from=not-a-date",
                    "?from=2026-12-18T00:00:00Z&to=2026-12-10T00:00:00Z",
                    "?from=2026-06-01T00:00:00Z&to=2026-07-01T00:00:00Z",
                    "?sensorIds=' OR 1=1--",
                    "?statistic=" + "A".repeat(1000),
                    "?metrics=TEMPERATURE&metrics=HUMIDITY&metrics=\u0000",
            };

            for (String queryString : hostile) {
                MvcResult result = query(queryString).andReturn();
                String body = result.getResponse().getContentAsString();

                assertThat(result.getResponse().getStatus())
                        .as("no hostile query may cause a 500: %s", queryString)
                        .isNotEqualTo(500);
                assertThat(body).as("response to %s", queryString)
                        .doesNotContain("org.springframework", "com.fasterxml", "com.weatherstation",
                                "java.lang", "java.time", "org.postgresql", "Exception",
                                "\tat ", "SELECT ", "GROUP BY");
            }
        }
    }
}
