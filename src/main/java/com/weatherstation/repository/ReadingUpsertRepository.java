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
 * Idempotent, batched insertion of readings.
 *
 * <p>Ingestion does not go through JPA. Two reasons:
 *
 * <ol>
 *   <li><b>Correctness.</b> Deduplication must be decided by the database, not by the
 *       application. A read-then-insert would race: two concurrent requests carrying the same
 *       reading both see "not present" and both insert, and the unique index then fails one of
 *       them with an exception the caller never should have seen.
 *       {@code ON CONFLICT DO NOTHING} pushes that decision into the index, where it is atomic
 *       (DEC-004).</li>
 *   <li><b>Throughput.</b> A backfill arrives as hundreds of rows at once. One batched statement
 *       beats hundreds of entity persists and the flush they imply.</li>
 * </ol>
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
     * Inserts every row that is not already present.
     *
     * @return how many rows were stored and how many were already held. A duplicate is reported,
     *         never thrown: a sensor replaying a cached payload is behaving correctly.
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
     * A result of 1 means stored, 0 means the unique index already held it.
     *
     * <p>This counting depends on the driver reporting per-statement row counts. It would break
     * silently under {@code reWriteBatchedInserts=true}, which collapses a batch into one
     * multi-row INSERT and returns {@code SUCCESS_NO_INFO}. That option is deliberately not
     * enabled, and this method fails loudly rather than quietly miscounting if it ever is.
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
