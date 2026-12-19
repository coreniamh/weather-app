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
 * The aggregate read path: one grouped statement, always. Native SQL, because JPA would load
 * every row into the JVM to aggregate it there -- at 346,000 rows a day, the difference between
 * a query and an outage.
 *
 * <p>The {@code %s} is filled from {@link Statistic#sqlFunction()}, an enum constant parsed
 * upstream, so only {@code min}, {@code max}, {@code sum} and {@code avg} can reach it.
 * Everything caller-supplied is bound, filter lists as arrays rather than an assembled
 * {@code IN (?, ?, ?)}: the SQL text never varies with input, one plan serves every request, and
 * an empty list is a non-case rather than the syntax error {@code IN ()} would be.
 */
@Repository
public class ReadingAggregateRepository {

    /** {@code %s} takes the aggregate function. The {@code cardinality} guards make "no filter"
     *  mean "all" without the SQL changing shape. Range is half-open, matching {@link QueryRange}. */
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
     * Rounds computed statistics, leaves selected ones alone (see
     * {@link Statistic#selectsAnActualReading()}). In {@code numeric}, which rounds in base 10 —
     * rounding a binary double in Java rounds twice and can print 8.41 for a true 8.415.
     */
    private String valueExpression(Statistic statistic) {
        String aggregate = "%s(r.value)".formatted(statistic.sqlFunction());
        return statistic.selectsAnActualReading()
                ? aggregate
                : "round((%s)::numeric, 2)::float8".formatted(aggregate);
    }
}
