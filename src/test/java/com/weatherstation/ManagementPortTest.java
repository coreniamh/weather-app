package com.weatherstation;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Actuator is reachable on the management port and nowhere else.
 *
 * <p>This is the control that replaces authentication, which is out of scope (OI-03). Since
 * nothing can ever be authorised, {@code show-details: when-authorized} would hide the details
 * permanently — safety bought by destroying the diagnostics the endpoint exists for. A port is a
 * boundary that enforces itself: production simply does not publish it.
 *
 * <p>Asserted on a real server because the claim is about ports, and a port is exactly what
 * MockMvc does not have.
 *
 * <p>{@code @AutoConfigureObservability} is load-bearing, not decoration. Spring Boot disables
 * metrics export in tests by default, so without it the Prometheus registry is never created and
 * {@code /actuator/prometheus} returns 404 on <em>every</em> port — which would make the
 * assertion below that it is absent from the API port pass for entirely the wrong reason. The
 * same trap as L-22, caught this time before it was committed.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureObservability
class ManagementPortTest extends AbstractIntegrationTest {

    @DynamicPropertySource
    static void managementPort(DynamicPropertyRegistry registry) {
        // 0 = another random port, so this never collides with the configured 9090.
        registry.add("management.server.port", () -> "0");
    }

    @LocalServerPort
    int apiPort;

    @LocalManagementPort
    int managementPort;

    private HttpResponse<String> get(int port, String path) throws Exception {
        try (HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10)).build()) {
            return client.send(HttpRequest.newBuilder()
                            .uri(URI.create("http://localhost:" + port + path))
                            .timeout(Duration.ofSeconds(15))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    @DisplayName("the API port serves the API and no actuator endpoint at all")
    void apiPortHasNoActuator() throws Exception {
        assertThat(get(apiPort, "/actuator/health").statusCode())
                .as("health must not be on the published port").isEqualTo(404);
        assertThat(get(apiPort, "/actuator/prometheus").statusCode())
                .as("the metric set leaks more than health ever did").isEqualTo(404);
        assertThat(get(apiPort, "/actuator").statusCode()).isEqualTo(404);

        // The API itself is unaffected: a query still answers on the published port.
        assertThat(get(apiPort, "/api/v1/readings/query?sensorIds=SENSOR-001").statusCode())
                .as("moving actuator must not move the API").isEqualTo(200);
    }

    @Test
    @DisplayName("the management port serves health with the details an operator needs")
    void managementPortHasDetails() throws Exception {
        HttpResponse<String> health = get(managementPort, "/actuator/health");

        assertThat(health.statusCode()).isEqualTo(200);
        assertThat(health.body())
                .as("a bare {\"status\":\"DOWN\"} would tell an operator nothing")
                .contains("\"status\":\"UP\"")
                .contains("\"db\"");
        // Ingest first, then scrape. The service's counters are registered on first use, and
        // until something is ingested the scrape output carries only JVM and HTTP metrics.
        // Doing it in this order closes a gap nothing else covers: IngestionMetricsTest asserts
        // the counters are incremented by reading the MeterRegistry directly, which proves
        // nothing about whether an operator can actually see them.
        assertThat(ingestOneReading()).isIn(200, 201);

        HttpResponse<String> prometheus = get(managementPort, "/actuator/prometheus");
        assertThat(prometheus.statusCode()).isEqualTo(200);
        assertThat(prometheus.body())
                .as("the scrape endpoint must carry this service's own counters, not just the JVM's")
                .contains("weather_readings_accepted_total");
    }

    /** Posts one valid bundle to the API port, timestamped just behind the real clock. */
    private int ingestOneReading() throws Exception {
        String body = ("{\"sensorId\":\"SENSOR-001\",\"recordedAt\":\"%s\","
                + "\"metrics\":{\"temperature\":8.4}}")
                .formatted(java.time.Instant.now().minusSeconds(60)
                        .truncatedTo(java.time.temporal.ChronoUnit.SECONDS));

        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder()
                                    .uri(URI.create("http://localhost:" + apiPort + "/api/v1/readings"))
                                    .header("Content-Type", "application/json")
                                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                            HttpResponse.BodyHandlers.ofString())
                    .statusCode();
        }
    }

    @Test
    @DisplayName("BREAK: the two ports are genuinely different")
    void portsAreDistinct() {
        // Guards against a misconfiguration that would silently put actuator back on the API
        // port and make every assertion above vacuously true.
        assertThat(managementPort).isNotEqualTo(apiPort);
    }
}
