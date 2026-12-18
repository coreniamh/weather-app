package com.weatherstation;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The request-body byte cap, over a real socket.
 *
 * <p>MockMvc cannot test this. It builds a request object directly and always knows the body's
 * length, so every MockMvc request is in effect {@code Content-Length}-declared — the exact case
 * the old filter already handled. A chunked body, the case it did <em>not</em> handle, only
 * exists if something actually speaks HTTP/1.1 down a socket. Hence a real server on a real port.
 *
 * <p>The two oversized tests send <b>byte-for-byte identical bodies</b> and differ only in whether
 * the length is declared. That is deliberate: it isolates the framing as the single variable, and
 * the two distinct {@code detail} messages prove which of the filter's two layers refused each
 * one. A test that only asserted "413" would pass even if the counting layer were deleted.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(FixedClockConfig.class)
class RequestBodySizeLimitTest extends AbstractIntegrationTest {

    /** Comfortably over the configured 4 MiB cap. */
    private static final int BODY_BYTES = 5 * 1024 * 1024;

    private static final String BUNDLE = """
            {"sensorId":"SENSOR-001","recordedAt":"2026-12-18T11:00:00Z",\
            "metrics":{"temperature":8.4,"humidity":71.0,"pressure":1012.0}}""";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @BeforeEach
    void clean() {
        // Some tests here store a row and others assert nothing was stored; without this the
        // suite would pass or fail on JUnit's method ordering.
        jdbcTemplate.update("DELETE FROM reading");
    }

    /**
     * A syntactically valid batch, padded past the cap. Valid on purpose: if the body were junk,
     * a 413 would prove nothing, because the parser would reject it on the first token and the
     * byte cap would never be reached. This body would be accepted were it not for its size.
     */
    private static byte[] oversizedBatch() {
        StringBuilder body = new StringBuilder(BODY_BYTES + 1024)
                .append("{\"readings\":[").append(BUNDLE);
        while (body.length() < BODY_BYTES) {
            body.append(',').append(BUNDLE);
        }
        return body.append("]}").toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String batchOf(String sensorId, String time) {
        return """
                {"readings":[{"sensorId":"%s","recordedAt":"%s",\
                "metrics":{"temperature":8.4}}]}""".formatted(sensorId, time);
    }

    private HttpResponse<String> send(HttpRequest.BodyPublisher body) throws Exception {
        try (HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .build()) {

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("http://localhost:" + port + "/api/v1/readings/batch"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(30))
                    .POST(body)
                    .build();

            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    /** Same bytes, but an unknown length, so HttpClient frames it as chunked. */
    private static HttpRequest.BodyPublisher chunked(byte[] body) {
        return HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body));
    }

    private int storedRows() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM reading", Integer.class);
    }

    @Test
    @DisplayName("an ordinary small body is unaffected by the wrapper, declared or chunked")
    void smallBodyUnaffected() throws Exception {
        HttpResponse<String> declared = send(
                HttpRequest.BodyPublishers.ofString(batchOf("SENSOR-001", "2026-12-18T11:00:00Z")));
        assertThat(declared.statusCode()).as("declared length").isEqualTo(201);

        HttpResponse<String> chunkedResponse = send(chunked(
                batchOf("SENSOR-002", "2026-12-18T11:00:00Z").getBytes(StandardCharsets.UTF_8)));
        assertThat(chunkedResponse.statusCode())
                .as("chunked, the framing that bypassed the old filter")
                .isEqualTo(201);

        assertThat(storedRows()).isEqualTo(2);
    }

    @Test
    @DisplayName("a declared 5 MiB body is refused by the Content-Length layer, naming its size")
    void declaredLengthRefused() throws Exception {
        byte[] body = oversizedBatch();

        HttpResponse<String> response = send(HttpRequest.BodyPublishers.ofByteArray(body));

        assertThat(response.statusCode()).isEqualTo(413);
        assertThat(response.headers().firstValue("Content-Type"))
                .hasValueSatisfying(type -> assertThat(type).contains("application/problem+json"));
        assertThat(response.body())
                .contains("\"status\":413")
                .contains("Request body of " + body.length + " bytes")
                .contains("4194304");
        assertThat(storedRows()).isZero();
    }

    @Test
    @DisplayName("BREAK: an identical 5 MiB body sent chunked, with no Content-Length, is also 413")
    void chunkedBodyRefused() throws Exception {
        // This is the request that walked straight past the old filter (F-08) and reached Jackson.
        HttpResponse<String> response = send(chunked(oversizedBatch()));

        assertThat(response.statusCode())
                .as("a chunked oversized body must be refused, not merely undeclared")
                .isEqualTo(413);
        assertThat(response.body())
                .contains("\"status\":413")
                .contains("\"limit\":4194304")
                // Distinguishes the counting layer from the Content-Length layer: this path
                // cannot state the body's true size, and says so rather than inventing one.
                .contains("did not declare a Content-Length");
        assertThat(response.body())
                .as("no byte count may be claimed, because none was observed")
                .doesNotContain("Request body of ");
        assertThat(storedRows()).isZero();
    }

    @Test
    @DisplayName("BREAK: the server still ingests normally after a chunked rejection")
    void serverSurvives() throws Exception {
        send(chunked(oversizedBatch()));

        HttpResponse<String> valid = send(HttpRequest.BodyPublishers
                .ofString(batchOf("SENSOR-003", "2026-12-18T11:30:00Z")));

        assertThat(valid.statusCode()).isEqualTo(201);
        assertThat(valid.body()).contains("\"accepted\":1");
        assertThat(storedRows()).isEqualTo(1);
    }
}
