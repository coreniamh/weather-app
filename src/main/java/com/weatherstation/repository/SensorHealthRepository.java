package com.weatherstation.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.util.List;

/**
 * When each active sensor last reported, in one query.
 *
 * <p>A {@code LEFT JOIN LATERAL}, not a grouped {@code max(recorded_at)}. The grouped form reads
 * every row in the table to produce 500 numbers, because PostgreSQL has no loose index scan; the
 * lateral form is 500 descending index probes that each stop at the first row, so the cost
 * follows the fleet rather than the history. {@code LEFT} rather than inner so that sensors which
 * have never reported -- the ones most worth knowing about -- are not dropped.
 *
 * <p>Keys off {@code recorded_at}, not {@code received_at}: a backfill landing today with last
 * week's readings means the sensor is talking, not that it is up to date. Inactive sensors are
 * excluded in SQL, so a decommissioned station cannot alert forever.
 */
@Repository
public class SensorHealthRepository {

    private static final String LAST_SEEN_SQL = """
            SELECT s.external_id                AS sensor_id,
                   s.name                      AS name,
                   s.location                  AS location,
                   s.expected_interval_seconds AS expected_interval_seconds,
                   latest.recorded_at          AS last_reading_at
            FROM sensor s
            LEFT JOIN LATERAL (
                SELECT r.recorded_at
                FROM reading r
                WHERE r.sensor_id = s.id
                ORDER BY r.recorded_at DESC
                LIMIT 1
            ) AS latest ON true
            WHERE s.active = true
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
