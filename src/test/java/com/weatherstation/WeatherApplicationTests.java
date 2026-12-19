package com.weatherstation;

import com.weatherstation.config.WeatherProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Smoke test: the application starts against a real PostgreSQL, Flyway runs, and configuration
 * binds. Because {@code ddl-auto=validate} is set, a passing context load is itself the
 * assertion that the JPA entities and the Flyway migrations agree.
 */
class WeatherApplicationTests extends AbstractIntegrationTest {

    @Autowired
    WeatherProperties properties;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("context starts, which also proves entities match the migrated schema")
    void contextLoads() {
        assertThat(POSTGRES.isRunning()).isTrue();
    }

    @Test
    @DisplayName("Flyway applied every migration")
    void flywayApplied() {
        Integer applied = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE success = true", Integer.class);
        assertThat(applied).as("V1 baseline, V2 seed, V3 health index").isEqualTo(3);
    }

    @Test
    @DisplayName("retention is derived from the max query span, not configured separately")
    void retentionIsDerived() {
        assertThat(properties.query().maxSpanDays()).isEqualTo(31);
        assertThat(properties.retention().bufferDays()).isEqualTo(4);
        assertThat(properties.retentionDays())
                .as("retention = max query span + buffer")
                .isEqualTo(35);
    }
}
