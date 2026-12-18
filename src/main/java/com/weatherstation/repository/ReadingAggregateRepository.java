package com.weatherstation.repository;

import com.weatherstation.domain.MetricType;
import com.weatherstation.domain.Statistic;
import com.weatherstation.service.QueryRange;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.sql.Timestamp;
import java.util.Collection;
import java.util.List;

/**
 * The aggregate read path: one grouped SQL statement, always.
 *
 * <p><b>Why native SQL.</b> The work is "group five metrics across up to 500 sensors and return
 * four numbers" — JPA would either load every row into the JVM to aggregate in Java, or need a
 * JPQL aggregate that cannot express the optional filters without string building anyway. At
 * 346,000 rows a day, loading rows to average them in Java is not a style preference, it is the
 * difference between a query and an outage.
 *
 * <p><b>Why it is still injection-safe.</b> The SQL is one compile-time constant with a single
 * {@code %s}, filled from {@link Statistic#sqlFunction()} — a value derived from an enum constant
 * that was parsed before it got here, so the only four strings that can ever reach that slot are
 * {@code min}, {@code max}, {@code sum} and {@code avg}. Caller-supplied values — sensor ids,
 * metric names, both timestamps — are bound as parameters, never concatenated.
 *
 * <p><b>Why arrays rather than a built {@code IN} list.</b> An {@code IN (?, ?, ?)} clause has to
 * be assembled per request, which means the SQL text varies with user input — the exact shape a
 * reviewer has to check by hand every time it changes, and the exact shape PostgreSQL cannot
 * reuse a plan for. {@code = ANY(?)} binds the whole list as one parameter, so the statement is
 * fixed, one prepared plan serves every request, and an empty list is a non-case rather than the
 * syntax error {@code IN ()} would be.
 */
@Repository
public class ReadingAggregateRepository {

    /**
     * {@code %s} takes the aggregate function; everything else is bound.
     *
     * <p>The two {@code cardinality(?) = 0 OR} guards make "no filter" mean "all", without the
     * SQL changing shape. The range is half-open, matching {@link QueryRange}.
     */
    private static final String AGGREGATE_SQL = """
            SELECT s.external_id                 AS sensor_id,
                   r.metric                      AS metric,
                   %s                             AS value,
                   count(*)                      AS sample_count
            FROM reading r
            JOIN sensor s ON s.id = r.sensor_id
            WHERE r.recorded_at >= ?
              AND r.recorded_at <  ?
              AND (cardinality(?) = 0 OR r.metric      = ANY (?))
              AND (cardinality(?) = 0 OR s.external_id = ANY (?))
            GROUP BY s.external_id, r.metric
            ORDER BY s.external_id, r.metric
            """;

    private final JdbcTemplate jdbcTemplate;

    public ReadingAggregateRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public List<MetricAggregateRow> aggregate(QueryRange range,
                                              Statistic statistic,
                                              Collection<MetricType> metrics,
                                              Collection<String> sensorIds) {

        String sql = AGGREGATE_SQL.formatted(valueExpression(statistic));
        String[] metricNames = metrics.stream().map(Enum::name).toArray(String[]::new);
        String[] sensors = sensorIds.toArray(String[]::new);

        return jdbcTemplate.query(sql, statement -> {
            Array metricArray = statement.getConnection().createArrayOf("text", metricNames);
            Array sensorArray = statement.getConnection().createArrayOf("text", sensors);
            statement.setTimestamp(1, Timestamp.from(range.from()));
            statement.setTimestamp(2, Timestamp.from(range.to()));
            statement.setArray(3, metricArray);
            statement.setArray(4, metricArray);
            statement.setArray(5, sensorArray);
            statement.setArray(6, sensorArray);
        }, (resultSet, rowNumber) -> new MetricAggregateRow(
                resultSet.getString("sensor_id"),
                MetricType.valueOf(resultSet.getString("metric")),
                resultSet.getDouble("value"),
                resultSet.getLong("sample_count")));
    }

    /**
     * Rounds computed statistics and leaves selected ones alone (see
     * {@link Statistic#selectsAnActualReading()}).
     *
     * <p>Rounding happens in {@code numeric}, not in Java. Casting the double result to
     * {@code numeric} rounds in base 10, which is the base the two decimal places are expressed
     * in; rounding a binary double in Java rounds twice and can still print 8.41 for a true 8.415.
     */
    private String valueExpression(Statistic statistic) {
        String aggregate = "%s(r.value)".formatted(statistic.sqlFunction());
        return statistic.selectsAnActualReading()
                ? aggregate
                : "round((%s)::numeric, 2)::float8".formatted(aggregate);
    }
}
