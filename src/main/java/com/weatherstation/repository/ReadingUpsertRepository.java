package com.weatherstation.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;

/**
 * Idempotent, batched insertion of readings. Not through JPA, for two reasons.
 *
 * <p>Correctness: a read-then-insert races, since two concurrent requests carrying the same
 * reading both see "not present" and the unique index then fails one with an exception the caller
 * should never see. {@code ON CONFLICT DO NOTHING} makes the decision atomic, in the index.
 *
 * <p>Throughput: a backfill arrives as hundreds of rows, and one batched statement beats hundreds
 * of entity persists.
 */
@Repository
public class ReadingUpsertRepository {

    private static final String UPSERT = """
            INSERT INTO reading (sensor_id, metric, value, recorded_at, received_at)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT (sensor_id, metric, recorded_at) DO NOTHING
            """;

    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;

    public ReadingUpsertRepository(JdbcTemplate jdbcTemplate, Clock clock) {
        this.jdbcTemplate = jdbcTemplate;
        this.clock = clock;
    }

    /**
     * @return rows stored and rows already held. A duplicate is reported, never thrown: a sensor
     *         replaying a cached payload is behaving correctly.
     */
    public UpsertOutcome upsertAll(List<ReadingRow> rows) {
        if (rows == null || rows.isEmpty()) {
            return UpsertOutcome.EMPTY;
        }

        Timestamp receivedAt = Timestamp.from(Instant.now(clock));

        int[] results = jdbcTemplate.batchUpdate(UPSERT, new org.springframework.jdbc.core.BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                ReadingRow row = rows.get(i);
                ps.setLong(1, row.sensorId());
                ps.setString(2, row.metric().name());
                ps.setDouble(3, row.value());
                ps.setTimestamp(4, Timestamp.from(row.recordedAt()));
                ps.setTimestamp(5, receivedAt);
            }

            @Override
            public int getBatchSize() {
                return rows.size();
            }
        });

        return tally(results);
    }

    /**
     * 1 means stored, 0 means the index already held it.
     *
     * <p>Depends on the driver reporting per-statement counts, which
     * {@code reWriteBatchedInserts=true} would silently break by collapsing the batch and
     * returning {@code SUCCESS_NO_INFO}. Fails loudly rather than miscounting if it is ever set.
     */
    private UpsertOutcome tally(int[] results) {
        int inserted = 0;
        int duplicates = 0;
        for (int result : results) {
            if (result == Statement.SUCCESS_NO_INFO || result == Statement.EXECUTE_FAILED) {
                throw new IllegalStateException(
                        "JDBC driver did not report per-row update counts (got " + result + "). "
                        + "Duplicate detection cannot be trusted; check that "
                        + "reWriteBatchedInserts is not enabled on the datasource.");
            }
            if (result > 0) {
                inserted++;
            } else {
                duplicates++;
            }
        }
        return new UpsertOutcome(inserted, duplicates);
    }
}
