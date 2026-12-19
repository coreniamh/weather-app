#!/usr/bin/env bash
# M5 scale validation: load a full retention window and measure the query plans.
#
# This is a measuring tool, not part of the demo. It DELETES every reading, loads ~12M rows
# directly in SQL, and reports plans and latencies. Loading takes a few minutes.
#
#   ./scripts/scale-test.sh            # 35 days, the full retention window
#   ./scripts/scale-test.sh 7          # 7 days, for a quicker look
#
# Rows are generated in SQL rather than through the API on purpose: the question here is how the
# query plans behave against a full table, and pushing 3M bundles through HTTP would measure the
# ingest path instead while taking hours. Ingest throughput is measured separately at the end.
set -euo pipefail

DAYS="${1:-35}"
COMPOSE="${COMPOSE:-docker compose}"
API="${API:-http://localhost:8080}"
SENSOR="SENSOR-001"

psql() { $COMPOSE exec -T postgres psql -U weather -d weather -v ON_ERROR_STOP=1 "$@"; }
say() { printf '\n\033[1m%s\033[0m\n' "$*"; }
rule() { printf '%s\n' "----------------------------------------------------------------------"; }

if ! $COMPOSE ps --services --filter status=running 2>/dev/null | grep -q postgres; then
    echo "postgres is not running. Start it with: docker compose up -d" >&2
    exit 1
fi

say "M5 scale validation: $DAYS day(s) of fleet traffic"
[ -z "${SKIP_LOAD:-}" ] && echo "This deletes every reading in the database."

# ----------------------------------------------------------------------------------------------
# Load
# ----------------------------------------------------------------------------------------------
# One statement per day, so progress is visible and no single transaction holds 12M rows. Each
# sensor generates at its own cadence straight from expected_interval_seconds, so the 300/200
# split in the fleet produces the real mix rather than a uniform one.
if [ -n "${SKIP_LOAD:-}" ]; then
    say "Measuring the table as it stands (SKIP_LOAD set)"
else
say "Loading"
psql -c "TRUNCATE reading;" > /dev/null
load_start=$(date +%s)

for day in $(seq "$DAYS" -1 1); do
    psql -q -c "
        INSERT INTO reading (sensor_id, metric, value, recorded_at, received_at)
        SELECT s.id,
               m.metric,
               CASE m.metric
                   WHEN 'TEMPERATURE' THEN  5 + 12 * random()
                   WHEN 'HUMIDITY'    THEN 45 + 50 * random()
                   WHEN 'PRESSURE'    THEN 985 + 40 * random()
                   ELSE                      0 + 25 * random()
               END,
               ts,
               ts
        FROM sensor s
        CROSS JOIN LATERAL generate_series(
            date_trunc('second', now()) - make_interval(days => $day),
            date_trunc('second', now()) - make_interval(days => $day) + interval '1 day'
                - interval '1 second',
            make_interval(secs => s.expected_interval_seconds)
        ) AS ts
        CROSS JOIN (VALUES ('TEMPERATURE'), ('HUMIDITY'), ('PRESSURE'), ('WIND_SPEED'))
            AS m(metric)
        WHERE s.active = true;
    " > /dev/null
    printf '  day -%-3s loaded\r' "$day"
done
load_seconds=$(( $(date +%s) - load_start ))
printf '\n  %s day(s) in %ss\n' "$DAYS" "$load_seconds"

fi

# Always, even when the load is skipped. Without it the visibility map is unset, every "index only"
# scan still visits the heap, and the measurement describes a table no running service ever has --
# autovacuum keeps a live table in the vacuumed state this measures.
say "Vacuuming and analysing"
psql -q -c "VACUUM (ANALYZE) reading;" > /dev/null

say "Table at steady state"
psql -c "
    SELECT to_char(count(*), 'FM999,999,999')            AS rows,
           pg_size_pretty(pg_relation_size('reading'))   AS heap,
           pg_size_pretty(pg_indexes_size('reading'))    AS indexes,
           pg_size_pretty(pg_total_relation_size('reading')) AS total
    FROM reading;"

# ----------------------------------------------------------------------------------------------
# Plans
# ----------------------------------------------------------------------------------------------
# Verbatim from ReadingAggregateRepository, cardinality guards included: the guards are the whole
# reason "no filter" needs no second statement, and leaving them out of the measurement would
# measure a query the service never sends.
aggregate_sql() {   # $1 = range interval, $2 = metrics array, $3 = sensors array
    cat <<SQL
    SELECT s.external_id                 AS sensor_id,
           r.metric                      AS metric,
           round((avg(r.value))::numeric, 2)::float8 AS value,
           count(*)                      AS sample_count
    FROM reading r
    JOIN sensor s ON s.id = r.sensor_id
    WHERE r.recorded_at >= now() - interval '$1'
      AND r.recorded_at <  now()
      AND (cardinality($2) = 0 OR r.metric      = ANY ($2))
      AND (cardinality($3) = 0 OR s.external_id = ANY ($3))
    GROUP BY s.external_id, r.metric
    ORDER BY s.external_id, r.metric
SQL
}

Q_ONE_SENSOR=$(aggregate_sql "7 days" "ARRAY['TEMPERATURE','HUMIDITY']::text[]" "ARRAY['$SENSOR']::text[]")
# resolveMetrics returns EnumSet.allOf, so "all metrics" reaches SQL as five listed values and
# the metrics cardinality guard is unreachable. Both forms are measured to see whether that
# matters.
Q_ALL_SENSORS=$(aggregate_sql "30 days" \
    "ARRAY['TEMPERATURE','HUMIDITY','PRESSURE','WIND_SPEED','RAINFALL']::text[]" \
    "ARRAY[]::text[]")
Q_ALL_SENSORS_NO_METRIC_FILTER=$(aggregate_sql "30 days" "ARRAY[]::text[]" "ARRAY[]::text[]")
Q_ONE_SENSOR_NO_GUARDS="
    SELECT s.external_id, r.metric, round((avg(r.value))::numeric, 2)::float8, count(*)
    FROM reading r JOIN sensor s ON s.id = r.sensor_id
    WHERE r.recorded_at >= now() - interval '7 days' AND r.recorded_at < now()
      AND r.metric = ANY (ARRAY['TEMPERATURE','HUMIDITY'])
      AND s.external_id = ANY (ARRAY['$SENSOR'])
    GROUP BY s.external_id, r.metric
    ORDER BY s.external_id, r.metric"

Q_EMPTY_RANGE="
    SELECT s.external_id, r.metric, avg(r.value), count(*)
    FROM reading r JOIN sensor s ON s.id = r.sensor_id
    WHERE r.recorded_at >= now() - interval '34 days' AND r.recorded_at < now() - interval '33 days'
      AND (cardinality(ARRAY[]::text[]) = 0 OR r.metric = ANY (ARRAY[]::text[]))
      AND (cardinality(ARRAY['SENSOR-499']::text[]) = 0
           OR s.external_id = ANY (ARRAY['SENSOR-499']::text[]))
    GROUP BY s.external_id, r.metric"

Q_HEALTH_LATERAL="
    SELECT s.external_id, latest.recorded_at
    FROM sensor s
    LEFT JOIN LATERAL (
        SELECT r.recorded_at FROM reading r
        WHERE r.sensor_id = s.id ORDER BY r.recorded_at DESC LIMIT 1
    ) AS latest ON true
    WHERE s.active = true
    ORDER BY s.external_id"

Q_HEALTH_GROUPED="
    SELECT s.external_id, max(r.recorded_at)
    FROM sensor s
    LEFT JOIN reading r ON r.sensor_id = s.id
    WHERE s.active = true
    GROUP BY s.external_id
    ORDER BY s.external_id"

explain() {
    say "$1"
    psql -c "EXPLAIN (ANALYZE, BUFFERS) $2"
}

explain "Plan: one sensor, 7 days, 2 metrics (the brief's own query)" "$Q_ONE_SENSOR"
explain "Plan: the same query without the cardinality guards, for comparison" "$Q_ONE_SENSOR_NO_GUARDS"
explain "Plan: every sensor, every metric, 30 days (the widest legal query)" "$Q_ALL_SENSORS"
explain "Plan: the same with no metric filter at all, for comparison" "$Q_ALL_SENSORS_NO_METRIC_FILTER"
explain "Plan: a one-day range with no readings in it, at volume" "$Q_EMPTY_RANGE"
explain "Plan: sensor health, as built (LEFT JOIN LATERAL)" "$Q_HEALTH_LATERAL"
explain "Plan: sensor health, as it was (grouped max)" "$Q_HEALTH_GROUPED"

# ----------------------------------------------------------------------------------------------
# Latency
# ----------------------------------------------------------------------------------------------
# PostgreSQL's own reported execution time, so the numbers exclude client and network cost. Twenty
# samples: the first is cold, the rest warm, which is what a service under steady load sees.
latency() {
    local label="$1" sql="$2" samples=()
    for _ in $(seq 1 20); do
        samples+=("$(psql -t -A -c "EXPLAIN (ANALYZE) $sql" | awk -F': ' '/Execution Time/ {print $2}' | awk '{print $1}')")
    done
    printf '%s\n' "${samples[@]}" | python3 -c "
import sys
xs = sorted(float(line) for line in sys.stdin if line.strip())
print('  %-52s p50 %8.1f ms   p95 %8.1f ms   max %8.1f ms' % ('$label', xs[len(xs)//2], xs[min(len(xs)-1, -(-95*len(xs)//100)-1)], xs[-1]))"
}

say "Latency over 20 runs each (PostgreSQL execution time)"
rule
latency "one sensor, 7 days, 2 metrics" "$Q_ONE_SENSOR"
latency "the same, without the cardinality guards" "$Q_ONE_SENSOR_NO_GUARDS"
latency "every sensor, 30 days, all metrics" "$Q_ALL_SENSORS"
latency "the same with no metric filter at all" "$Q_ALL_SENSORS_NO_METRIC_FILTER"
latency "empty one-day range" "$Q_EMPTY_RANGE"
latency "sensor health (lateral)" "$Q_HEALTH_LATERAL"
latency "sensor health (grouped max)" "$Q_HEALTH_GROUPED"
rule

# ----------------------------------------------------------------------------------------------
# Break: are the indexes earning their keep?
# ----------------------------------------------------------------------------------------------
# Each drop runs inside a transaction that is rolled back, so the index is never actually lost
# and the script cannot leave the database worse than it found it.
without_index() {
    say "Without $1: $2"
    psql -c "
        BEGIN;
        DROP INDEX $1;
        EXPLAIN (ANALYZE, BUFFERS) $3;
        ROLLBACK;" | grep -E "Scan on|Scan using|Execution Time" 
}

say "BREAK: dropping each index in turn (rolled back, never committed)"
without_index idx_reading_sensor_time "sensor health" "$Q_HEALTH_LATERAL"
without_index idx_reading_metric_time "every sensor, 30 days" "$Q_ALL_SENSORS"
without_index uq_reading_dedup "one sensor, 7 days" "$Q_ONE_SENSOR"

# ----------------------------------------------------------------------------------------------
# Ingest throughput, through the real API
# ----------------------------------------------------------------------------------------------
if curl -fsS -o /dev/null "$API/actuator/health" 2>/dev/null \
   || curl -fsS -o /dev/null "http://localhost:9090/actuator/health" 2>/dev/null; then
    say "Ingest throughput against the loaded table"

    # 500 bundles of 4 metrics = 2,000 rows in one request, dated inside the retention window and
    # far enough from the generated rows not to collide with them.
    payload=$(python3 - <<'PY'
import datetime, json
base = datetime.datetime.now(datetime.timezone.utc).replace(microsecond=0) - datetime.timedelta(hours=2)
bundles = [{
    "sensorId": "SENSOR-%03d" % (1 + i % 300),
    "recordedAt": (base + datetime.timedelta(seconds=7 * i)).isoformat().replace("+00:00", "Z"),
    "metrics": {"TEMPERATURE": 8.1, "HUMIDITY": 70.2, "PRESSURE": 1001.3, "WIND_SPEED": 4.4},
} for i in range(500)]
print(json.dumps({"readings": bundles}))
PY
)
    elapsed=$(curl -s -o /tmp/scale-ingest.json -w '%{time_total}' \
        -X POST "$API/api/v1/readings/batch" \
        -H 'Content-Type: application/json' --data-binary "$payload")
    echo "  500 bundles / 2,000 rows in ${elapsed}s"
    python3 -c "
import json
d = json.load(open('/tmp/scale-ingest.json'))
print('  response: accepted %d, duplicates %d, rejected %d' %
      (d['accepted'], d['duplicatesIgnored'], d['rejectedCount']))
print('  %.0f rows/sec against a table of 12M; the fleet produces 4' % (2000 / $elapsed))"
else
    say "Skipping ingest throughput: the app is not reachable at $API"
fi

say "Done. The readings table is still loaded; docker compose down -v clears it."
