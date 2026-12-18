package com.weatherstation;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.exception.FlywayValidateException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Finding F-03, carried over from M0 where no migration yet existed to tamper with.
 *
 * <p>The claim being tested is that an edited migration cannot slip into a deployed environment
 * unnoticed. If someone changes an already-applied migration file instead of adding a new one,
 * the schema on disk and the schema in the database diverge silently — the worst kind of drift,
 * because every test passes locally against a freshly built database.
 *
 * <p>Uses its own container: it mutates {@code flyway_schema_history}, which would corrupt the
 * shared container the rest of the suite depends on.
 */
class FlywayChecksumTamperTest {

    @Test
    @DisplayName("an altered migration fails validation instead of drifting silently")
    void tamperedChecksumIsDetected() throws Exception {
        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();

            Flyway flyway = Flyway.configure()
                    .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                    .locations("classpath:db/migration")
                    .load();

            assertThat(flyway.migrate().migrationsExecuted).isEqualTo(2);
            flyway.validate();   // clean baseline: must not throw

            // Simulate someone editing V1 after it had already been applied.
            try (Connection connection = DriverManager.getConnection(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                 Statement statement = connection.createStatement()) {
                int updated = statement.executeUpdate(
                        "UPDATE flyway_schema_history SET checksum = checksum + 1 "
                        + "WHERE version = '1'");
                assertThat(updated).isEqualTo(1);
            }

            assertThatThrownBy(flyway::validate)
                    .isInstanceOf(FlywayValidateException.class)
                    .hasMessageContaining("checksum mismatch");
        }
    }
}
