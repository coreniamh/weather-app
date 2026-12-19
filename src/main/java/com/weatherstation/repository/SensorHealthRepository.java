package com.weatherstation.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.util.List;

/**
 * When each active sensor last reported, in one query.
 *
 * <p>A {@code LEFT JOIN}, not an inner one: a sensor that has never reported must still appear, and
 * an inner join would drop exactly the sensors most worth knowing about. The aggregate keys off
 * {@code recorded_at}, never {@code received_at} — a backfill landing today carrying readings from
 * last week says the sensor is talking again but does not mean it is up to date, and the two
 * timestamps exist precisely so this distinction is expressible.
 *
 * <p>Inactive sensors are excluded in SQL rather than filtered afterwards, so a decommissioned
 * station costs nothing and cannot alert.
 */
@Repository
public class SensorHealthRepository {

    private static final String LAST_SEEN_SQL = """
            SELECT s.external_id                AS sensor_id,
                   s.name                      AS name,
                   s.location                  AS location,
                   s.expected_interval_seconds AS expected_interval_seconds,
                   max(r.recorded_at)          AS last_reading_at
            FROM sensor s
            LEFT JOIN reading r ON r.sensor_id = s.id
            WHERE s.active = true
            GROUP BY s.external_id, s.name, s.location, s.expected_interval_seconds
            ORDER BY s.external_id
            """;

    private final JdbcTemplate jdbcTemplate;

    public SensorHealthRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public List<SensorLastSeenRow> lastSeenPerActiveSensor() {
        return jdbcTemplate.query(LAST_SEEN_SQL, (resultSet, rowNumber) -> {
            Timestamp lastSeen = resultSet.getTimestamp("last_reading_at");
            return new SensorLastSeenRow(
                    resultSet.getString("sensor_id"),
                    resultSet.getString("name"),
                    resultSet.getString("location"),
                    resultSet.getInt("expected_interval_seconds"),
                    lastSeen == null ? null : lastSeen.toInstant());
        });
    }
}
