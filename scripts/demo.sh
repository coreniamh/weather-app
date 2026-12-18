#!/usr/bin/env bash
# Seeds a day of readings and runs the brief's own example query.
#
# Everything is generated relative to now, so this works whenever it is run. An earlier version of
# the README hardcoded December 2026 timestamps, which would start returning
# OUTSIDE_RETENTION_WINDOW to anyone reading it five weeks later.
set -euo pipefail

API="${API:-http://localhost:8080}"
MANAGEMENT="${MANAGEMENT:-http://localhost:9090}"
SENSOR="${SENSOR:-SENSOR-001}"

# GNU date and BSD date disagree about relative arithmetic; support both.
ago() {
    date -u -v-"$1"H '+%Y-%m-%dT%H:00:00Z' 2>/dev/null \
        || date -u -d "$1 hours ago" '+%Y-%m-%dT%H:00:00Z'
}

say() { printf '\n\033[1m%s\033[0m\n' "$*"; }

say "Waiting for the service"
for _ in $(seq 1 60); do
    if curl -fsS -o /dev/null "$MANAGEMENT/actuator/health" 2>/dev/null; then
        echo "  up"
        break
    fi
    sleep 1
done

say "Seeding 12 hourly readings for $SENSOR"
bundles=""
for hour in $(seq 12 -1 1); do
    # Values drift gently so the statistics differ from one another.
    temp=$(awk "BEGIN{printf \"%.1f\", 7 + $hour * 0.17}")
    hum=$(awk "BEGIN{printf \"%.1f\", 68 + $hour * 0.4}")
    [ -n "$bundles" ] && bundles="$bundles,"
    bundles="$bundles{\"sensorId\":\"$SENSOR\",\"recordedAt\":\"$(ago "$hour")\",\"metrics\":{\"temperature\":$temp,\"humidity\":$hum,\"pressure\":1012.4}}"
done
curl -fsS -X POST "$API/api/v1/readings/batch" \
    -H 'Content-Type: application/json' \
    --data-binary "{\"readings\":[$bundles]}"

say "The brief's example: average temperature and humidity for $SENSOR over the last week"
echo "  GET /api/v1/readings/query?sensorIds=$SENSOR&metrics=TEMPERATURE,HUMIDITY&from=$(ago 168)"
curl -fsS --get "$API/api/v1/readings/query" \
    --data-urlencode "sensorIds=$SENSOR" \
    --data-urlencode "metrics=TEMPERATURE,HUMIDITY" \
    --data-urlencode "from=$(ago 168)"

say "The same window, as MIN, MAX and SUM"
for stat in MIN MAX SUM; do
    printf '  %-4s ' "$stat"
    curl -fsS --get "$API/api/v1/readings/query" \
        --data-urlencode "sensorIds=$SENSOR" \
        --data-urlencode "metrics=TEMPERATURE" \
        --data-urlencode "statistic=$stat" \
        --data-urlencode "from=$(ago 168)"
    echo
done

say "Replaying the same batch is idempotent"
curl -fsS -X POST "$API/api/v1/readings/batch" \
    -H 'Content-Type: application/json' \
    --data-binary "{\"readings\":[$bundles]}"

say "A range older than the 35-day retention horizon is refused, not answered empty"
curl -sS --get "$API/api/v1/readings/query" \
    --data-urlencode "from=$(ago 4320)" \
    --data-urlencode "to=$(ago 3600)" | head -c 400
echo

say "An unknown sensor is 404, not an empty result"
curl -sS -o /dev/null -w '  status %{http_code}\n' \
    --get "$API/api/v1/readings/query" --data-urlencode "sensorIds=NO-SUCH-SENSOR"

printf '\n\033[1mDone.\033[0m Metrics: %s/actuator/prometheus\n\n' "$MANAGEMENT"
