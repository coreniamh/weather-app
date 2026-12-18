package com.weatherstation;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

import java.util.Locale;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * What a single bundle may contain, and what happens when it contains nonsense.
 *
 * <p>These exist because of a review finding, and the finding is worth stating: strict JSON
 * duplicate-key detection (DEC-019) was presented as the guard against a bundle contradicting
 * itself, and it is not sufficient. It compares <em>raw</em> keys, while metric names are parsed
 * case-insensitively, so {@code TEMPERATURE} and {@code temperature} passed the guard as two
 * distinct keys and collided only after normalisation — one row inserted, the other absorbed by
 * {@code ON CONFLICT DO NOTHING} and reported to the client as an idempotent replay. A real
 * reading was discarded and the response said everything was fine.
 */
@AutoConfigureMockMvc
@Import(FixedClockConfig.class)
class BundleIntegrityTest extends AbstractIntegrationTest {

    private static final String URL = "/api/v1/readings";
    private static final String TIME = "2026-12-18T11:00:00Z";

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @BeforeEach
    void clean() {
        jdbcTemplate.update("DELETE FROM reading");
    }

    private ResultActions postBundle(String metricsJson) throws Exception {
        return mockMvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON).content("""
                {"sensorId":"SENSOR-001","recordedAt":"%s","metrics":%s}"""
                .formatted(TIME, metricsJson)));
    }

    /** Posts the given bundles as one batch; every %s in the text becomes the valid timestamp. */
    private ResultActions postBatch(String bundlesJson) throws Exception {
        String body = "{\"readings\":[" + bundlesJson.replace("%s", TIME) + "]}";
        return mockMvc.perform(post(URL + "/batch")
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private int storedRows() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM reading", Integer.class);
    }

    @Test
    @DisplayName("BREAK: two spellings of one metric are both rejected, not silently merged")
    void caseVariantKeysAreRejected() throws Exception {
        postBundle("""
                {"TEMPERATURE":8.4,"temperature":22.1}""")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.accepted").value(0))
                // The critical assertion: this must NOT be reported as a duplicate. A duplicate
                // means "you already sent this", and an operator reading the duplicates counter
                // takes it as sensors retrying -- not as readings being destroyed.
                .andExpect(jsonPath("$.duplicatesIgnored").value(0))
                .andExpect(jsonPath("$.rejectedCount").value(2))
                .andExpect(jsonPath("$.rejected[0].reason").value("DUPLICATE_METRIC"));

        assertThat(storedRows())
                .as("neither contradictory value may be stored")
                .isZero();
    }

    @Test
    @DisplayName("BREAK: a contradiction does not take the rest of the bundle down with it")
    void goodMetricsSurviveAContradiction() throws Exception {
        postBundle("""
                {"TEMPERATURE":8.4,"temperature":22.1,"humidity":71.0}""")
                .andExpect(status().isMultiStatus())
                .andExpect(jsonPath("$.accepted").value(1))
                .andExpect(jsonPath("$.rejectedCount").value(2));

        assertThat(jdbcTemplate.queryForList("SELECT metric FROM reading", String.class))
                .containsExactly("HUMIDITY");
    }

    @Test
    @DisplayName("BREAK: a contradiction is refused even when both values agree")
    void identicalValuesStillRejected() throws Exception {
        // Harmless to merge, but accepting it would make a payload's validity depend on its
        // numbers -- the same request accepted or refused according to the data it carries.
        postBundle("""
                {"TEMPERATURE":8.4,"temperature":8.4}""")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.rejectedCount").value(2));

        assertThat(storedRows()).isZero();
    }

    @Test
    @DisplayName("mixed casing on its own is still accepted; only collisions are refused")
    void mixedCasingAloneIsFine() throws Exception {
        // Third-party firmware is inconsistent about casing, and rejecting it outright would be
        // unhelpful. Case-insensitive parsing is the deliberate choice; the collision is the bug.
        postBundle("""
                {"TEMPERATURE":8.4,"Humidity":71.0,"pressure":1012.0}""")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.accepted").value(3));
    }

    @Test
    @DisplayName("BREAK: two bundles contradicting each other in one batch must not lose a reading")
    void contradictionAcrossBundlesInOneBatch() throws Exception {
        // The same sensor, metric and instant, submitted twice in one request with different
        // values. DEC-029 fixed this within a single bundle; across bundles both rows were built,
        // the second hit ON CONFLICT DO NOTHING, and 22.1 was discarded and counted as an
        // idempotent replay -- the identical failure, one layer out (F-25).
        postBatch("""
                {"sensorId":"SENSOR-001","recordedAt":"%s","metrics":{"TEMPERATURE":8.4}},
                {"sensorId":"SENSOR-001","recordedAt":"%s","metrics":{"TEMPERATURE":22.1}}""")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.accepted").value(0))
                .andExpect(jsonPath("$.duplicatesIgnored").value(0))
                .andExpect(jsonPath("$.rejectedCount").value(2))
                .andExpect(jsonPath("$.rejected[0].reason").value("CONTRADICTORY_VALUE"));

        assertThat(storedRows()).as("neither contradictory value may be stored").isZero();
    }

    @Test
    @DisplayName("a contradiction does not discard unrelated readings in the same batch")
    void contradictionDoesNotSinkTheRestOfTheBatch() throws Exception {
        postBatch("""
                {"sensorId":"SENSOR-001","recordedAt":"%s","metrics":{"TEMPERATURE":8.4}},
                {"sensorId":"SENSOR-001","recordedAt":"%s","metrics":{"TEMPERATURE":22.1}},
                {"sensorId":"SENSOR-002","recordedAt":"%s","metrics":{"TEMPERATURE":9.9}}""")
                .andExpect(status().isMultiStatus())
                .andExpect(jsonPath("$.accepted").value(1))
                .andExpect(jsonPath("$.rejectedCount").value(2));

        assertThat(jdbcTemplate.queryForList("SELECT value FROM reading", Double.class))
                .containsExactly(9.9);
    }

    @Test
    @DisplayName("an identical reading sent twice in one batch is still an ordinary duplicate")
    void identicalAcrossBundlesIsStillADuplicate() throws Exception {
        // The distinction that matters: a client resending the same reading is behaving
        // correctly and must stay a duplicate. Only a disagreement is a contradiction.
        postBatch("""
                {"sensorId":"SENSOR-001","recordedAt":"%s","metrics":{"TEMPERATURE":8.4}},
                {"sensorId":"SENSOR-001","recordedAt":"%s","metrics":{"TEMPERATURE":8.4}}""")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.accepted").value(1))
                .andExpect(jsonPath("$.duplicatesIgnored").value(1))
                .andExpect(jsonPath("$.rejectedCount").value(0));

        assertThat(storedRows()).isEqualTo(1);
    }

    @Test
    @DisplayName("BREAK: a bundle of 20,000 keys cannot amplify a small request into a huge reply")
    void metricCountIsBounded() throws Exception {
        String metrics = IntStream.range(0, 20_000)
                .mapToObj("\"unknown_metric_%d\":1.0"::formatted)
                .collect(Collectors.joining(",", "{", "}"));

        MvcResult result = postBundle(metrics)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.rejectedCount").value(1))
                .andExpect(jsonPath("$.rejected[0].reason").value("TOO_MANY_METRICS"))
                .andReturn();

        int responseBytes = result.getResponse().getContentAsString().length();
        assertThat(responseBytes)
                .as("the reply to an abusive bundle must be small, not proportional to it")
                .isLessThan(1_000);
    }

    @Test
    @DisplayName("BREAK: a long metric key is not echoed back in full")
    void longMetricKeyIsAbbreviated() throws Exception {
        String key = "x".repeat(5_000);
        MvcResult result = postBundle("{\"%s\":1.0}".formatted(key))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.rejected[0].reason").value("UNKNOWN_METRIC"))
                .andReturn();

        assertThat(result.getResponse().getContentAsString())
                .as("an echoed key is capped, so a small request cannot force a large reply")
                .doesNotContain("x".repeat(100));
    }

    @Test
    @DisplayName("BREAK: many rejections are truncated but rejectedCount stays truthful")
    void rejectionListIsTruncatedButCountIsNot() throws Exception {
        // 150 bundles, every one naming an unknown sensor: 150 rejections, 100 reported.
        String bundles = IntStream.range(0, 150)
                .mapToObj(i -> """
                        {"sensorId":"NO-SUCH-%d","recordedAt":"%s","metrics":{"temperature":8.4}}"""
                        .formatted(i, TIME))
                .collect(Collectors.joining(",", "{\"readings\":[", "]}"));

        mockMvc.perform(post(URL + "/batch").contentType(MediaType.APPLICATION_JSON).content(bundles))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.rejectedCount").value(150))
                .andExpect(jsonPath("$.rejected.length()").value(100));
    }

    @Test
    @DisplayName("metric and statistic parsing does not depend on the JVM's default locale")
    void parsingIsLocaleIndependent() {
        Locale original = Locale.getDefault();
        try {
            // Turkish folds 'i' to a dotted capital İ, so "humidity" would become "HUMİDİTY" and
            // every lowercase metric name a real sensor sends would be rejected.
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));

            assertThat(com.weatherstation.domain.MetricType.parse("humidity"))
                    .as("lowercase metric under a Turkish default locale").isPresent();
            assertThat(com.weatherstation.domain.Statistic.parse("min"))
                    .as("lowercase statistic under a Turkish default locale").isPresent();
        } finally {
            Locale.setDefault(original);
        }
    }
}
