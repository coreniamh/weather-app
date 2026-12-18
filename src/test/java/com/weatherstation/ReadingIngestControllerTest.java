package com.weatherstation;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@AutoConfigureMockMvc
@Import(FixedClockConfig.class)
class ReadingIngestControllerTest extends AbstractIntegrationTest {

    private static final String URL = "/api/v1/readings";
    private static final String BATCH_URL = "/api/v1/readings/batch";

    /** Comfortably inside both guards, given the fixed clock. */
    private static final String VALID_TIME = "2026-12-18T11:00:00Z";

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @BeforeEach
    void clean() {
        jdbcTemplate.update("DELETE FROM reading");
    }

    private int storedRows() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM reading", Integer.class);
    }

    private static String bundle(String sensorId, String time, String metricsJson) {
        return """
                {"sensorId":"%s","recordedAt":"%s","metrics":%s}"""
                .formatted(sensorId, time, metricsJson);
    }

    private org.springframework.test.web.servlet.ResultActions postJson(String url, String body)
            throws Exception {
        return mockMvc.perform(post(url).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    // ------------------------------------------------------------------ happy paths

    @Nested
    @DisplayName("accepting readings")
    class HappyPath {

        @Test
        @DisplayName("a bundle of three metrics is stored and reported as created")
        void singleBundleStored() throws Exception {
            postJson(URL, bundle("SENSOR-001", VALID_TIME,
                    """
                    {"TEMPERATURE":8.4,"HUMIDITY":81.0,"PRESSURE":1012.3}"""))
                    .andExpect(status().isCreated())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                    .andExpect(jsonPath("$.accepted").value(3))
                    .andExpect(jsonPath("$.duplicatesIgnored").value(0))
                    .andExpect(jsonPath("$.rejectedCount").value(0));

            assertThat(storedRows()).isEqualTo(3);
        }

        @Test
        @DisplayName("replaying the same payload stores nothing and is not an error")
        void replayIsIdempotent() throws Exception {
            String payload = bundle("SENSOR-001", VALID_TIME, """
                    {"TEMPERATURE":8.4,"HUMIDITY":81.0}""");

            postJson(URL, payload).andExpect(status().isCreated());

            postJson(URL, payload)
                    .andExpect(status().isOk())   // 200, not 201: nothing new was created
                    .andExpect(jsonPath("$.accepted").value(0))
                    .andExpect(jsonPath("$.duplicatesIgnored").value(2));

            assertThat(storedRows()).isEqualTo(2);
        }

        @Test
        @DisplayName("a batch backfill is stored")
        void batchStored() throws Exception {
            String readings = IntStream.range(0, 10)
                    .mapToObj(i -> bundle("SENSOR-002",
                            // Hours 00-09: before the fixed clock's 12:00, so none trip the
                            // future-timestamp guard. An earlier revision of this test used
                            // 10:00-19:00 and the guard correctly rejected seven of them.
                            "2026-12-18T0%d:00:00Z".formatted(i),
                            """
                            {"TEMPERATURE":7.%d}""".formatted(i)))
                    .collect(Collectors.joining(",", "{\"readings\":[", "]}"));

            postJson(BATCH_URL, readings)
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.accepted").value(10));

            assertThat(storedRows()).isEqualTo(10);
        }

        @Test
        @DisplayName("one bad bundle in fifty does not discard the other forty-nine")
        void partialBatchKeepsTheGoodOnes() throws Exception {
            String readings = IntStream.range(0, 50)
                    .mapToObj(i -> i == 23
                            ? bundle("SENSOR-NOPE", VALID_TIME, """
                                    {"TEMPERATURE":8.0}""")
                            : bundle("SENSOR-003",
                                    "2026-12-18T%02d:%02d:00Z".formatted(i / 60, i % 60),
                                    """
                                    {"TEMPERATURE":8.0}"""))
                    .collect(Collectors.joining(",", "{\"readings\":[", "]}"));

            postJson(BATCH_URL, readings)
                    .andExpect(status().isMultiStatus())     // 207: partly stored
                    .andExpect(jsonPath("$.accepted").value(49))
                    .andExpect(jsonPath("$.rejectedCount").value(1))
                    .andExpect(jsonPath("$.rejected[0].index").value(23))
                    .andExpect(jsonPath("$.rejected[0].sensorId").value("SENSOR-NOPE"))
                    .andExpect(jsonPath("$.rejected[0].reason").value("UNKNOWN_SENSOR"));

            assertThat(storedRows()).isEqualTo(49);
        }
    }

    // ------------------------------------------------------------------ break cases

    @Nested
    @DisplayName("BREAK: malformed or hostile input")
    class BreakCases {

        @Test
        @DisplayName("an unknown sensor is a clean rejection, not a foreign-key 500")
        void unknownSensor() throws Exception {
            postJson(URL, bundle("SENSOR-NOPE", VALID_TIME, """
                    {"TEMPERATURE":8.4}"""))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.rejected[0].reason").value("UNKNOWN_SENSOR"));
            assertThat(storedRows()).isZero();
        }

        @Test
        @DisplayName("an unknown metric name is rejected per-metric, keeping its siblings")
        void unknownMetricName() throws Exception {
            postJson(URL, bundle("SENSOR-001", VALID_TIME, """
                    {"TEMPRATURE":8.4,"HUMIDITY":80.0}"""))
                    .andExpect(status().isMultiStatus())
                    .andExpect(jsonPath("$.accepted").value(1))
                    .andExpect(jsonPath("$.rejected[0].metric").value("TEMPRATURE"))
                    .andExpect(jsonPath("$.rejected[0].reason").value("UNKNOWN_METRIC"));
            assertThat(storedRows()).isEqualTo(1);
        }

        @Test
        @DisplayName("an empty metrics map is refused by validation")
        void emptyMetrics() throws Exception {
            postJson(URL, bundle("SENSOR-001", VALID_TIME, "{}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.errors.metrics").exists());
        }

        @Test
        @DisplayName("a null metric value is reported, not stored as zero")
        void nullMetricValue() throws Exception {
            postJson(URL, bundle("SENSOR-001", VALID_TIME, """
                    {"TEMPERATURE":null}"""))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.rejected[0].reason").value("VALUE_MISSING"));
            assertThat(storedRows()).isZero();
        }

        @Test
        @DisplayName("out-of-range values are rejected with the bound named")
        void outOfRange() throws Exception {
            postJson(URL, bundle("SENSOR-001", VALID_TIME, """
                    {"HUMIDITY":150.0,"TEMPERATURE":-9999.0,"PRESSURE":0.0}"""))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.rejectedCount").value(3))
                    .andExpect(jsonPath("$.rejected[?(@.metric=='HUMIDITY')].reason")
                            .value("VALUE_OUT_OF_RANGE"))
                    .andExpect(jsonPath("$.rejected[?(@.metric=='HUMIDITY')].detail")
                            .value(org.hamcrest.Matchers.hasItem(
                                    org.hamcrest.Matchers.containsString("100.0"))));
            assertThat(storedRows()).isZero();
        }

        @Test
        @DisplayName("an enormous but finite value is out of range, not an overflow")
        void enormousValue() throws Exception {
            postJson(URL, bundle("SENSOR-001", VALID_TIME, """
                    {"TEMPERATURE":1e308}"""))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.rejected[0].reason").value("VALUE_OUT_OF_RANGE"));
        }

        @Test
        @DisplayName("NaN and Infinity are not valid JSON and are refused by the parser")
        void nonNumericLiterals() throws Exception {
            postJson(URL, bundle("SENSOR-001", VALID_TIME, """
                    {"TEMPERATURE":NaN}"""))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.title").value("Malformed request body"));

            postJson(URL, bundle("SENSOR-001", VALID_TIME, """
                    {"TEMPERATURE":Infinity}"""))
                    .andExpect(status().isBadRequest());

            assertThat(storedRows()).isZero();
        }

        @Test
        @DisplayName("F-04 closed: a reading dated 2100 is now refused at ingestion")
        void futureTimestampRejected() throws Exception {
            postJson(URL, bundle("SENSOR-001", "2100-01-01T00:00:00Z", """
                    {"TEMPERATURE":8.4}"""))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.rejected[0].reason").value("TIMESTAMP_IN_FUTURE"));
            assertThat(storedRows()).isZero();
        }

        @Test
        @DisplayName("a reading just inside the clock-skew tolerance is accepted")
        void smallClockSkewTolerated() throws Exception {
            postJson(URL, bundle("SENSOR-001", "2026-12-18T12:04:00Z", """
                    {"TEMPERATURE":8.4}"""))
                    .andExpect(status().isCreated());
        }

        @Test
        @DisplayName("a reading older than retention is refused, because no query could return it")
        void beforeRetentionHorizonRejected() throws Exception {
            postJson(URL, bundle("SENSOR-001", "1970-01-01T00:00:00Z", """
                    {"TEMPERATURE":8.4}"""))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.rejected[0].reason").value("OUTSIDE_RETENTION_WINDOW"));

            postJson(URL, bundle("SENSOR-001", "2026-10-01T00:00:00Z", """
                    {"TEMPERATURE":8.4}"""))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.rejected[0].reason").value("OUTSIDE_RETENTION_WINDOW"));

            assertThat(storedRows()).isZero();
        }

        @Test
        @DisplayName("a timestamp with no offset is refused rather than assumed to be UTC")
        void timestampWithoutOffset() throws Exception {
            postJson(URL, bundle("SENSOR-001", "2026-12-18T11:00:00", """
                    {"TEMPERATURE":8.4}"""))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.detail")
                            .value(org.hamcrest.Matchers.containsString("ISO-8601")));
        }

        @Test
        @DisplayName("a malformed timestamp names the expected format")
        void malformedTimestamp() throws Exception {
            postJson(URL, bundle("SENSOR-001", "yesterday-ish", """
                    {"TEMPERATURE":8.4}"""))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.detail")
                            .value(org.hamcrest.Matchers.containsString("2026-12-18T10:05:00Z")));
        }

        @Test
        @DisplayName("a bundle repeating a metric key is refused, not silently resolved")
        void duplicateJsonKey() throws Exception {
            postJson(URL, bundle("SENSOR-001", VALID_TIME, """
                    {"TEMPERATURE":8.4,"TEMPERATURE":22.1}"""))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.detail")
                            .value(org.hamcrest.Matchers.containsString("repeats a JSON key")));
            assertThat(storedRows()).isZero();
        }

        @Test
        @DisplayName("malformed JSON is a clean 400")
        void malformedJson() throws Exception {
            postJson(URL, "{\"sensorId\": \"SENSOR-001\", ")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.detail").value("The request body is not valid JSON."));
        }

        @Test
        @DisplayName("a non-JSON content type is 415, not 500")
        void wrongContentType() throws Exception {
            mockMvc.perform(post(URL).contentType(MediaType.TEXT_PLAIN).content("temperature=8.4"))
                    .andExpect(status().isUnsupportedMediaType());
        }

        @Test
        @DisplayName("a batch over the cap is 413 and states the limit")
        void batchOverCap() throws Exception {
            String readings = IntStream.range(0, 1001)
                    .mapToObj(i -> bundle("SENSOR-001", VALID_TIME, """
                            {"TEMPERATURE":8.0}"""))
                    .collect(Collectors.joining(",", "{\"readings\":[", "]}"));

            postJson(BATCH_URL, readings)
                    .andExpect(status().isPayloadTooLarge())
                    .andExpect(jsonPath("$.limit").value(1000))
                    .andExpect(jsonPath("$.submitted").value(1001));

            assertThat(storedRows()).as("nothing stored from a rejected batch").isZero();
        }

        @Test
        @DisplayName("an empty batch is a 400, not a silent success")
        void emptyBatch() throws Exception {
            postJson(BATCH_URL, "{\"readings\":[]}")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.errors.readings").exists());
        }

        @Test
        @DisplayName("a blank sensor id is refused by validation")
        void blankSensorId() throws Exception {
            postJson(URL, bundle("", VALID_TIME, """
                    {"TEMPERATURE":8.4}"""))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.errors.sensorId").exists());
        }

        @Test
        @DisplayName("an absurdly long sensor id is refused by length, not by the database")
        void oversizedSensorId() throws Exception {
            postJson(URL, bundle("S".repeat(10_000), VALID_TIME, """
                    {"TEMPERATURE":8.4}"""))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.errors.sensorId").exists());
        }

        @Test
        @DisplayName("duplicates within one batch are absorbed by the index")
        void duplicatesWithinOneBatch() throws Exception {
            String one = bundle("SENSOR-001", VALID_TIME, """
                    {"TEMPERATURE":8.4}""");
            postJson(BATCH_URL, "{\"readings\":[" + one + "," + one + "," + one + "]}")
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.accepted").value(1))
                    .andExpect(jsonPath("$.duplicatesIgnored").value(2));

            assertThat(storedRows()).isEqualTo(1);
        }

        @Test
        @DisplayName("an oversized body is refused by byte count, before the parser builds it")
        void oversizedRequestBody() throws Exception {
            // The batch cap counts bundles, but only after Jackson has materialised the whole
            // list. Without a byte limit a huge array is fully parsed before anything checks
            // how long it is, so the cap alone does not protect the heap.
            byte[] huge = ("{\"readings\":[" + "x".repeat(5 * 1024 * 1024) + "]}")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);

            mockMvc.perform(post(BATCH_URL).contentType(MediaType.APPLICATION_JSON).content(huge))
                    .andExpect(status().isPayloadTooLarge())
                    .andExpect(jsonPath("$.detail")
                            .value(org.hamcrest.Matchers.containsString("exceeds the maximum")));

            assertThat(storedRows()).isZero();
        }

        @Test
        @DisplayName("no error response leaks a stack trace, SQL, or an internal type name")
        void noInternalsLeak() throws Exception {
            String[] hostilePayloads = {
                    "{\"sensorId\": \"SENSOR-001\", ",
                    bundle("SENSOR-001", "nonsense", "{\"TEMPERATURE\":8.4}"),
                    bundle("SENSOR-NOPE", VALID_TIME, "{\"TEMPERATURE\":8.4}"),
                    bundle("SENSOR-001", VALID_TIME, "{\"TEMPERATURE\":NaN}"),
                    bundle("SENSOR-001", VALID_TIME, "{\"X\":1}"),
                    "{\"readings\":[]}",
                    "[]",
                    "null",
                    "\"just a string\""
            };

            for (String payload : hostilePayloads) {
                MvcResult result = postJson(URL, payload).andReturn();
                String body = result.getResponse().getContentAsString();

                assertThat(body)
                        .as("response to payload %s must not leak internals", payload)
                        .doesNotContain("org.springframework")
                        .doesNotContain("com.fasterxml")
                        .doesNotContain("com.weatherstation")
                        .doesNotContain("java.lang")
                        .doesNotContain("java.time")
                        .doesNotContain("org.postgresql")
                        .doesNotContain("Exception")
                        .doesNotContain("\tat ")
                        .doesNotContain("INSERT INTO")
                        .doesNotContain("SELECT ");
                assertThat(result.getResponse().getStatus())
                        .as("payload %s must not produce a 500", payload)
                        .isNotEqualTo(500);
            }
        }
    }
}
