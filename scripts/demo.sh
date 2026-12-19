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
ready=
for _ in $(seq 1 60); do
    if curl -fsS -o /dev/null "$MANAGEMENT/actuator/health" 2>/dev/null; then
        ready=yes
        echo "  up"
        break
    fi
    sleep 1
done
if [ -z "$ready" ]; then
    # Without this the script carried on and failed with a bare connection error 20 lines later,
    # which reads as a broken demo rather than a service that never started.
    echo "  the service did not become healthy at $MANAGEMENT after 60s" >&2
    echo "  check: docker compose ps && docker compose logs app" >&2
    exit 1
fi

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

say "Fleet health: a fresh reading, an overdue one, and 498 that never reported"
# SENSOR-002 reports now (OK), SENSOR-003 reported 10 minutes ago (LATE against a 300s interval).
now_iso=$(date -u '+%Y-%m-%dT%H:%M:%SZ')
late_iso=$(date -u -v-10M '+%Y-%m-%dT%H:%M:%SZ' 2>/dev/null || date -u -d '10 minutes ago' '+%Y-%m-%dT%H:%M:%SZ')
for pair in "SENSOR-002:$now_iso" "SENSOR-003:$late_iso"; do
    curl -fsS -o /dev/null -X POST "$API/api/v1/readings" \
        -H 'Content-Type: application/json' \
        -d "{\"sensorId\":\"${pair%%:*}\",\"recordedAt\":\"${pair#*:}\",\"metrics\":{\"temperature\":8.4}}"
done
curl -fsS "$API/api/v1/sensors/health" \
    | python3 -c 'import json,sys; d=json.load(sys.stdin); print("  summary:", d["summary"]); print("  listed :", len(d["sensors"]), "sensors needing attention")' \
    2>/dev/null || curl -fsS "$API/api/v1/sensors/health" | head -c 300

say "The same thing as gauges, for an alert rule like weather_sensors_down > 0"
curl -fsS "$MANAGEMENT/actuator/prometheus" | grep -E '^weather_sensors_' || true

say "An unknown sensor is 404, not an empty result"
curl -sS -o /dev/null -w '  status %{http_code}\n' \
    --get "$API/api/v1/readings/query" --data-urlencode "sensorIds=NO-SUCH-SENSOR"

printf '\n\033[1mDone.\033[0m Metrics: %s/actuator/prometheus\n\n' "$MANAGEMENT"
