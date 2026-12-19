package com.weatherstation.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.util.List;

/**
 * When each active sensor last reported, in one query.
 *
 * <p>A {@code LEFT JOIN}: an inner one would drop sensors that have never reported, which are the
 * ones most worth knowing about. Keys off {@code recorded_at}, not {@code received_at} — a
 * backfill landing today with last week's readings means the sensor is talking, not up to date.
 *
 * <p>Inactive sensors are excluded in SQL, so a decommissioned station cannot alert.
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
