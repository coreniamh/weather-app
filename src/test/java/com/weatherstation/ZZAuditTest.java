package com.weatherstation;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@AutoConfigureMockMvc
@Import(FixedClockConfig.class)
class ZZAuditTest extends AbstractIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    private void show(String label, MvcResult r) throws Exception {
        String body = r.getResponse().getContentAsString();
        System.out.println("### " + label + " -> " + r.getResponse().getStatus() + " | "
            + (body.length() > 400 ? body.substring(0, 400) + "...[TRUNC]" : body));
    }

    private MvcResult post(String url, String body) throws Exception {
        return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(url).contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
    }

    @Test
    void audit() throws Exception {
        jdbc.update("DELETE FROM reading");
        long s1 = jdbc.queryForObject("select id from sensor where external_id='SENSOR-001'", Long.class);

        // seed: three temperature readings for rounding + half-open checks
        jdbc.update("INSERT INTO reading(sensor_id,metric,value,recorded_at,received_at) VALUES "
            + "(?,'TEMPERATURE',8.41,'2026-12-18T09:00:00Z','2026-12-18T09:00:00Z'),"
            + "(?,'TEMPERATURE',8.42,'2026-12-18T10:00:00Z','2026-12-18T10:00:00Z'),"
            + "(?,'TEMPERATURE',8.43,'2026-12-18T11:00:00Z','2026-12-18T11:00:00Z')", s1, s1, s1);

        // C1: is an explicitly supplied sub-second `from` echoed truncated to the second?
        show("C1 subsecond-from echo", mvc.perform(get("/api/v1/readings/query")
            .param("from","2026-12-17T12:00:00.123456789Z").param("sensorIds","SENSOR-001")).andReturn());

        // C2: half-open [from,to) - reading exactly at `to` must be excluded
        show("C2 half-open (to=11:00, 3 readings seeded, expect count 2)", mvc.perform(get("/api/v1/readings/query")
            .param("from","2026-12-17T11:00:00Z").param("to","2026-12-18T11:00:00Z")
            .param("sensorIds","SENSOR-001").param("metrics","TEMPERATURE")).andReturn());

        // C3: AVG rounded to 2dp, MIN/MAX exact
        show("C3 AVG rounded", mvc.perform(get("/api/v1/readings/query")
            .param("sensorIds","SENSOR-001").param("metrics","TEMPERATURE").param("statistic","AVG")).andReturn());
        show("C3 MIN exact", mvc.perform(get("/api/v1/readings/query")
            .param("sensorIds","SENSOR-001").param("metrics","TEMPERATURE").param("statistic","MIN")).andReturn());
        show("C3 SUM rounded", mvc.perform(get("/api/v1/readings/query")
            .param("sensorIds","SENSOR-001").param("metrics","TEMPERATURE").param("statistic","SUM")).andReturn());

        // C4: unknown sensor -> 404 naming all unknowns
        show("C4 unknown sensors", mvc.perform(get("/api/v1/readings/query")
            .param("sensorIds","NOPE-1,NOPE-2,SENSOR-001")).andReturn());

        // C6: span boundaries - exactly 1 day, 1 day minus 1s, exactly 31 days, 31 days plus 1s
        show("C6 exactly 1 day", mvc.perform(get("/api/v1/readings/query")
            .param("from","2026-12-17T12:00:00Z").param("to","2026-12-18T12:00:00Z")).andReturn());
        show("C6 1 day minus 1s", mvc.perform(get("/api/v1/readings/query")
            .param("from","2026-12-17T12:00:01Z").param("to","2026-12-18T12:00:00Z")).andReturn());
        show("C6 exactly 31 days", mvc.perform(get("/api/v1/readings/query")
            .param("from","2026-11-17T12:00:00Z").param("to","2026-12-18T12:00:00Z")).andReturn());
        show("C6 31 days plus 1s", mvc.perform(get("/api/v1/readings/query")
            .param("from","2026-11-17T11:59:59Z").param("to","2026-12-18T12:00:00Z")).andReturn());

        // C13: all params omitted
        show("C13 no params at all", mvc.perform(get("/api/v1/readings/query")).andReturn());
        // lowercase metric + statistic
        show("C13 lowercase metric/stat", mvc.perform(get("/api/v1/readings/query")
            .param("metrics","temperature").param("statistic","avg").param("sensorIds","SENSOR-001")).andReturn());

        // F-25 regression: contradictory across bundles
        show("F25 contradictory across bundles", post("/api/v1/readings/batch", """
            {"readings":[
              {"sensorId":"SENSOR-002","recordedAt":"2026-12-18T10:00:00Z","metrics":{"TEMPERATURE":8.4}},
              {"sensorId":"SENSOR-002","recordedAt":"2026-12-18T10:00:00Z","metrics":{"TEMPERATURE":22.1}}]}"""));
        System.out.println("### F25 stored rows for SENSOR-002: " + jdbc.queryForList(
            "select value from reading r join sensor s on s.id=r.sensor_id where s.external_id='SENSOR-002'"));

        // identical across bundles must still be a plain duplicate
        show("F25 identical across bundles", post("/api/v1/readings/batch", """
            {"readings":[
              {"sensorId":"SENSOR-003","recordedAt":"2026-12-18T10:00:00Z","metrics":{"TEMPERATURE":8.4}},
              {"sensorId":"SENSOR-003","recordedAt":"2026-12-18T10:00:00Z","metrics":{"TEMPERATURE":8.4}}]}"""));

        // C9: replay the same single reading -> 200 all duplicates
        post("/api/v1/readings", """
            {"sensorId":"SENSOR-004","recordedAt":"2026-12-18T10:00:00Z","metrics":{"TEMPERATURE":8.4}}""");
        show("C9 idempotent replay", post("/api/v1/readings", """
            {"sensorId":"SENSOR-004","recordedAt":"2026-12-18T10:00:00Z","metrics":{"TEMPERATURE":8.4}}"""));

        // C8: 1001 VALID bundles -> expect 413
        StringBuilder big = new StringBuilder("{\"readings\":[");
        for (int i = 0; i < 1001; i++) {
            if (i > 0) big.append(',');
            big.append("{\"sensorId\":\"SENSOR-005\",\"recordedAt\":\"2026-12-1")
               .append(8 - (i % 8)).append("T10:00:0").append(i % 10)
               .append("Z\",\"metrics\":{\"TEMPERATURE\":8.4}}");
        }
        big.append("]}");
        show("C8 1001 valid bundles", post("/api/v1/readings/batch", big.toString()));

        // C8b: 1001 bundles where one is INVALID -> 413 or 400?
        String withBad = big.toString().replaceFirst(
            "\\{\"sensorId\":\"SENSOR-005\"", "{\"sensorId\":\"\"");
        show("C8b 1001 bundles, one invalid", post("/api/v1/readings/batch", withBad));

        // C10: timestamp with no offset
        show("C10 naive timestamp", post("/api/v1/readings", """
            {"sensorId":"SENSOR-001","recordedAt":"2026-12-18T10:00:00","metrics":{"TEMPERATURE":8.4}}"""));

        // C11: >100 rejections -> truncated list, truthful count
        StringBuilder many = new StringBuilder("{\"readings\":[");
        for (int i = 0; i < 150; i++) {
            if (i > 0) many.append(',');
            many.append("{\"sensorId\":\"GHOST-").append(i)
                .append("\",\"recordedAt\":\"2026-12-18T10:00:00Z\",\"metrics\":{\"TEMPERATURE\":8.4}}");
        }
        many.append("]}");
        MvcResult r = post("/api/v1/readings/batch", many.toString());
        var json = new com.fasterxml.jackson.databind.ObjectMapper()
            .readTree(r.getResponse().getContentAsString());
        System.out.println("### C11 truncation -> status " + r.getResponse().getStatus()
            + " rejectedCount=" + json.get("rejectedCount").asInt()
            + " listSize=" + json.get("rejected").size());

        // reversed range
        show("reversed range", mvc.perform(get("/api/v1/readings/query")
            .param("from","2026-12-18T12:00:00Z").param("to","2026-12-17T12:00:00Z")).andReturn());
        // bad statistic / bad metric
        show("bad statistic", mvc.perform(get("/api/v1/readings/query").param("statistic","MEDIAN")).andReturn());
        show("bad metric", mvc.perform(get("/api/v1/readings/query").param("metrics","PLUTONIUM")).andReturn());
        show("bad instant", mvc.perform(get("/api/v1/readings/query").param("from","not-a-date")).andReturn());
    }
}
