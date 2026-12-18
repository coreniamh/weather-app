package com.weatherstation;

import com.weatherstation.domain.MetricType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The MetricType enum and the database CHECK constraint are two statements of the same rule, so
 * they can drift. This test fails if either gains a value the other lacks — in both directions,
 * because an enum constant with no constraint entry fails at insert time in production, while a
 * constraint entry with no enum constant fails at read time with an IllegalArgumentException.
 *
 * <p>Without this, adding a metric type would compile, pass every other test, and break only
 * once a sensor actually reported the new metric.
 */
class MetricTypeSchemaTest extends AbstractIntegrationTest {

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("enum and CHECK constraint list exactly the same metrics")
    void enumAndConstraintAgree() {
        String definition = jdbcTemplate.queryForObject(
                "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = ?",
                String.class, "ck_reading_metric");

        assertThat(definition).as("the constraint must exist").isNotNull();

        Matcher matcher = Pattern.compile("'([A-Z_]+)'").matcher(definition);
        List<String> inConstraint = matcher.results().map(r -> r.group(1)).sorted().toList();
        List<String> inEnum = Arrays.stream(MetricType.values()).map(Enum::name).sorted().toList();

        assertThat(inConstraint)
                .as("add a metric to MetricType and you must add a migration, and vice versa")
                .isEqualTo(inEnum);
    }

    @Test
    @DisplayName("a metric outside the enum is refused by the database")
    void unknownMetricIsRejected() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbcTemplate.update(
                        "INSERT INTO reading (sensor_id, metric, value, recorded_at, received_at) "
                        + "SELECT id, 'SUNSHINE', 1.0, now(), now() FROM sensor "
                        + "WHERE external_id = 'SENSOR-001'"))
                .hasMessageContaining("ck_reading_metric");
    }
}
