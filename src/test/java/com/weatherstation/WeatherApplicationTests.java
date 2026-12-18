package com.weatherstation;

import com.weatherstation.config.WeatherProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M0 smoke test: the application starts against a real PostgreSQL, Flyway initialises, and
 * configuration binds. Tests run against real Postgres rather than H2 by deliberate choice
 * (DEC-011) — the behaviour this design leans on is not faithfully emulated by H2.
 */
@SpringBootTest
@Testcontainers
class WeatherApplicationTests {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    WeatherProperties properties;

    @Autowired
    DataSource dataSource;

    @Test
    @DisplayName("application context starts against a real PostgreSQL")
    void contextLoads() {
        assertThat(postgres.isRunning()).isTrue();
    }

    @Test
    @DisplayName("Flyway initialises and owns the schema history")
    void flywayInitialises() throws Exception {
        try (var connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT count(*) FROM information_schema.tables " +
                     "WHERE table_name = 'flyway_schema_history'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1))
                    .as("Flyway must have created its history table")
                    .isEqualTo(1);
        }
    }

    @Test
    @DisplayName("retention is derived from the max query span, not configured separately")
    void retentionIsDerived() {
        assertThat(properties.query().maxSpanDays()).isEqualTo(31);
        assertThat(properties.retention().bufferDays()).isEqualTo(4);
        assertThat(properties.retentionDays())
                .as("DEC-012: retention = max query span + buffer")
                .isEqualTo(35);
    }
}
