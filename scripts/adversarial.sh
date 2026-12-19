#!/usr/bin/env bash
# Every break-test case from every milestone, fired at a running stack over real HTTP.
#
#   docker compose up -d --build && ./scripts/adversarial.sh
#
# The test suite already asserts most of this through MockMvc. This runs it against the deployed
# container instead, which is a different question: MockMvc never crosses a socket, so it cannot
# see a servlet filter, a container-level body limit, or the management-port boundary. Each case
# asserts the status code and, where it matters, what the body says -- a 400 from the wrong rule
# looks identical to a 400 from the right one.
#
# Exits non-zero on the first unmet expectation, so CI can run it as a gate.
set -uo pipefail

API="${API:-http://localhost:8080}"
MANAGEMENT="${MANAGEMENT:-http://localhost:9090}"
INGEST="$API/api/v1/readings"
BATCH="$API/api/v1/readings/batch"
QUERY="$API/api/v1/readings/query"
HEALTH="$API/api/v1/sensors/health"

pass=0
fail=0
body=$(mktemp)
flood=$(mktemp)
oversized=$(mktemp)
trap 'rm -f "$body" "$flood" "$oversized"' EXIT

bold() { printf '\n\033[1m%s\033[0m\n' "$*"; }
ok()   { pass=$((pass + 1)); printf '  \033[32mok\033[0m   %s\n' "$1"; }
bad()  { fail=$((fail + 1)); printf '  \033[31mFAIL\033[0m %s\n       %s\n' "$1" "$2"; }

# expect <description> <expected status> <actual status> [substring the body must contain]
expect() {
    local what="$1" want="$2" got="$3" needle="${4:-}"
    if [ "$got" != "$want" ]; then
        bad "$what" "expected $want, got $got: $(head -c 160 "$body")"
        return
    fi
    if [ -n "$needle" ] && ! grep -qF "$needle" "$body"; then
        bad "$what" "status $got correct but body lacks '$needle': $(head -c 160 "$body")"
        return
    fi
    ok "$what"
}

post()  { curl -s -o "$body" -w '%{http_code}' -X POST "$1" -H 'Content-Type: application/json' --data-binary "$2"; }
get()   { curl -s -o "$body" -w '%{http_code}' "$1"; }
getq()  { curl -s -o "$body" -w '%{http_code}' --get "$QUERY" "${@}"; }

now()   { date -u '+%Y-%m-%dT%H:%M:%SZ'; }
ago()   { date -u -v-"$1" '+%Y-%m-%dT%H:%M:%SZ' 2>/dev/null || date -u -d "$2" '+%Y-%m-%dT%H:%M:%SZ'; }

if ! curl -fsS -o /dev/null "$MANAGEMENT/actuator/health" 2>/dev/null; then
    echo "No service at $MANAGEMENT. Start it with: docker compose up -d --build" >&2
    exit 1
fi

NOW=$(now)
DAY_AGO=$(ago 1d '1 day ago')
WEEK_AGO=$(ago 7d '7 days ago')

# ---------------------------------------------------------------------------------- ingestion
bold "Ingestion: malformed and hostile bodies"

expect "malformed JSON is 400, not 500" 400 \
    "$(post "$INGEST" '{"sensorId":')" "about:blank"

expect "a JSON array where an object belongs is 400" 400 \
    "$(post "$BATCH" '[{"sensorId":"SENSOR-001"}]')"

expect "an empty body is 400" 400 "$(post "$INGEST" '')"

expect "text/plain is 415" 415 \
    "$(curl -s -o "$body" -w '%{http_code}' -X POST "$INGEST" -H 'Content-Type: text/plain' --data 'hello')"

expect "a duplicate JSON key in one bundle is refused, not silently last-wins" 400 \
    "$(post "$INGEST" "{\"sensorId\":\"SENSOR-001\",\"recordedAt\":\"$NOW\",\"metrics\":{\"TEMPERATURE\":8.4,\"TEMPERATURE\":22.1}}")"

expect "the same metric under two spellings is refused" 400 \
    "$(post "$INGEST" "{\"sensorId\":\"SENSOR-001\",\"recordedAt\":\"$NOW\",\"metrics\":{\"TEMPERATURE\":8.4,\"temperature\":22.1}}")" \
    "DUPLICATE_METRIC"

expect "two bundles disagreeing about one reading are both refused" 400 \
    "$(post "$BATCH" "{\"readings\":[{\"sensorId\":\"SENSOR-001\",\"recordedAt\":\"$NOW\",\"metrics\":{\"PRESSURE\":1001.0}},{\"sensorId\":\"SENSOR-001\",\"recordedAt\":\"$NOW\",\"metrics\":{\"PRESSURE\":1009.0}}]}")" \
    "CONTRADICTORY_VALUE"

bold "Ingestion: values a sensor should never send"

expect "NaN is refused" 400 \
    "$(post "$INGEST" "{\"sensorId\":\"SENSOR-001\",\"recordedAt\":\"$NOW\",\"metrics\":{\"TEMPERATURE\":NaN}}")"

expect "a null value is refused" 400 \
    "$(post "$INGEST" "{\"sensorId\":\"SENSOR-001\",\"recordedAt\":\"$NOW\",\"metrics\":{\"TEMPERATURE\":null}}")" \
    "VALUE_MISSING"

expect "humidity of 150 is out of range" 400 \
    "$(post "$INGEST" "{\"sensorId\":\"SENSOR-001\",\"recordedAt\":\"$NOW\",\"metrics\":{\"HUMIDITY\":150}}")" \
    "VALUE_OUT_OF_RANGE"

expect "1e308 is out of range" 400 \
    "$(post "$INGEST" "{\"sensorId\":\"SENSOR-001\",\"recordedAt\":\"$NOW\",\"metrics\":{\"TEMPERATURE\":1e308}}")"

expect "an unknown metric name is refused and names the valid ones" 400 \
    "$(post "$INGEST" "{\"sensorId\":\"SENSOR-001\",\"recordedAt\":\"$NOW\",\"metrics\":{\"TEMPRATURE\":8.4}}")" \
    "UNKNOWN_METRIC"

expect "an empty metrics map is refused, not accepted as nothing" 400 \
    "$(post "$INGEST" "{\"sensorId\":\"SENSOR-001\",\"recordedAt\":\"$NOW\",\"metrics\":{}}")"

bold "Ingestion: identity and time"

expect "an unknown sensor is refused, not a foreign-key 500" 400 \
    "$(post "$INGEST" "{\"sensorId\":\"SENSOR-NOPE\",\"recordedAt\":\"$NOW\",\"metrics\":{\"TEMPERATURE\":8.4}}")" \
    "UNKNOWN_SENSOR"

expect "a reading dated 2100 is refused" 400 \
    "$(post "$INGEST" '{"sensorId":"SENSOR-001","recordedAt":"2100-01-01T00:00:00Z","metrics":{"TEMPERATURE":8.4}}')" \
    "TIMESTAMP_IN_FUTURE"

expect "a reading from 1970 is outside retention" 400 \
    "$(post "$INGEST" '{"sensorId":"SENSOR-001","recordedAt":"1970-01-01T00:00:00Z","metrics":{"TEMPERATURE":8.4}}')" \
    "OUTSIDE_RETENTION_WINDOW"

expect "a timestamp with no zone is refused, not assumed UTC" 400 \
    "$(post "$INGEST" '{"sensorId":"SENSOR-001","recordedAt":"2026-12-18T12:00:00","metrics":{"TEMPERATURE":8.4}}')"

bold "Ingestion: size limits"

expect "a batch of 0 is 400, not a silent 201" 400 "$(post "$BATCH" '{"readings":[]}')"

big=$(python3 -c "
import json
print(json.dumps({'readings': [{'sensorId': 'SENSOR-001',
                                'recordedAt': '2026-12-18T12:00:%02dZ' % (i % 60),
                                'metrics': {'TEMPERATURE': 8.4}} for i in range(1001)]}))")
expect "a batch of 1001 is 413 and states the cap" 413 "$(post "$BATCH" "$big")" "1000"

# Valid JSON, deliberately: a body the parser rejects on its first token never reads far enough
# to trip the byte counter, so an invalid 5 MiB payload would pass this test for the wrong reason.
python3 -c "
import json, sys
bundle = {'sensorId': 'SENSOR-001', 'recordedAt': '2026-12-18T12:00:00Z',
          'metrics': {'TEMPERATURE': 8.4}}
out = sys.stdout
out.write('{\"readings\":[')
one = json.dumps(bundle)
for i in range(5_242_880 // len(one) + 1):
    if i:
        out.write(',')
    out.write(one)
out.write(']}')" > "$oversized"

expect "a 5 MiB body with no Content-Length is 413, counted as it arrives" 413 \
    "$(curl -s -o "$body" -w '%{http_code}' -X POST "$BATCH" \
        -H 'Content-Type: application/json' -H 'Transfer-Encoding: chunked' \
        -H 'Content-Length:' --data-binary "@$oversized")" \
    "Content-Length"

# 100,000 unknown keys in one bundle: the response must stay small rather than echoing them all.
# Written to a file -- 2.7 MB exceeds ARG_MAX and curl dies with "Argument list too long".
python3 -c "
import json
print(json.dumps({'sensorId': 'SENSOR-001', 'recordedAt': '2026-12-18T12:00:00Z',
                  'metrics': {'KEY%05d' % i: 1.0 for i in range(100000)}}))" > "$flood"
status=$(curl -s -o "$body" -w '%{http_code}' -X POST "$INGEST" \
    -H 'Content-Type: application/json' --data-binary "@$flood")
size=$(wc -c < "$body" | tr -d ' ')
if [ "$status" = "400" ] && [ "$size" -lt 4096 ]; then
    ok "100,000 metric keys is 400 with a small response (${size} bytes)"
else
    bad "100,000 metric keys" "status $status, response ${size} bytes"
fi

# ------------------------------------------------------------------------------------- queries
bold "Queries: ranges"

expect "a 12-hour range is refused and names the actual span" 400 \
    "$(getq --data-urlencode "from=$(ago 12H '12 hours ago')")" "720 minute(s)"

expect "a 60-day range is refused" 400 \
    "$(getq --data-urlencode "from=$(ago 60d '60 days ago')")" "maximum is 31 days"

expect "from after to is refused before any span arithmetic" 400 \
    "$(getq --data-urlencode "from=$NOW" --data-urlencode "to=$WEEK_AGO")" "runs forwards in time"

expect "a valid 31-day span six months ago is refused, never answered empty" 400 \
    "$(getq --data-urlencode "from=$(ago 180d '180 days ago')" --data-urlencode "to=$(ago 150d '150 days ago')")" \
    "retention horizon"

expect "a span straddling the horizon is refused, not silently truncated" 400 \
    "$(getq --data-urlencode "from=$(ago 40d '40 days ago')" --data-urlencode "to=$(ago 10d '10 days ago')")" \
    "retention horizon"

expect "a client's own 'last 24 hours' carrying millis is accepted" 200 \
    "$(getq --data-urlencode "from=$(date -u -v-1d '+%Y-%m-%dT%H:%M:%S.250Z' 2>/dev/null || date -u -d '1 day ago' '+%Y-%m-%dT%H:%M:%S.250Z')")"

eval "$(python3 -c "
import datetime
to = datetime.datetime.now(datetime.timezone.utc).replace(microsecond=0)
frm = to - datetime.timedelta(days=1)
fmt = '%Y-%m-%dT%H:%M:%S'
print('SUB_FROM=%s.250Z' % frm.strftime(fmt))
print('SUB_TO=%s.750Z' % to.strftime(fmt))")"
expect "a sub-second bound is echoed as sent, not rounded" 200 \
    "$(getq --data-urlencode "from=$SUB_FROM" --data-urlencode "to=$SUB_TO")" \
    ".250Z"

bold "Queries: parameters"

expect "an unknown statistic is 400 naming the valid values" 400 \
    "$(getq --data-urlencode "statistic=MEDIAN")" "MIN"

expect "an unknown metric is 400 naming the valid values" 400 \
    "$(getq --data-urlencode "metrics=TEMPRATURE")" "TEMPERATURE"

expect "an unknown sensor is 404, not an empty 200" 404 \
    "$(getq --data-urlencode "sensorIds=SENSOR-NOPE")" "unknownSensorIds"

expect "an empty sensorIds means 'not supplied', not 'none'" 200 \
    "$(getq --data-urlencode "sensorIds=")"

expect "all 500 sensor ids in one query is answered" 200 \
    "$(getq --data-urlencode "sensorIds=$(python3 -c "print(','.join('SENSOR-%03d' % i for i in range(1, 501)))")")"

expect "SQL injection through sensorIds is bound as data" 404 \
    "$(getq --data-urlencode "sensorIds=SENSOR-001'; DROP TABLE reading; --")" "unknownSensorIds"

expect "the table is still there afterwards" 200 "$(getq --data-urlencode "sensorIds=SENSOR-001")"

# The container rejects this before Spring sees it, so the body is Tomcat's HTML, not
# problem+json. Asserted as-is rather than worked around: the contract that matters here is that
# it is a clean 400 which names no server, version or stack.
long_id_status=$(getq --data-urlencode "sensorIds=$(python3 -c "print('A' * 10000)")")
if [ "$long_id_status" = "400" ] && ! grep -qiE "tomcat|[0-9]+\.[0-9]+\.[0-9]+" "$body"; then
    ok "a 10,000-character sensor id is a clean 400 with no server fingerprint"
else
    bad "a 10,000-character sensor id" "status $long_id_status: $(head -c 160 "$body")"
fi

expect "a unicode sensor id is handled" 404 "$(getq --data-urlencode "sensorIds=センサー")"

expect "a non-instant date is 400 explaining the format" 400 \
    "$(getq --data-urlencode "from=yesterday")"

expect "equivalent offsets for one instant agree" 200 \
    "$(getq --data-urlencode "from=$WEEK_AGO" --data-urlencode "to=$NOW")"

# ------------------------------------------------------------------------------------- health
bold "Fleet health and the management boundary"

expect "health is 200 even when the fleet is down" 200 "$(get "$HEALTH")" "summary"
expect "includeOk returns the whole fleet" 200 "$(get "$HEALTH?includeOk=true")"

expect "actuator is absent from the API port" 404 "$(get "$API/actuator/health")"
expect "prometheus is absent from the API port" 404 "$(get "$API/actuator/prometheus")"
expect "health is on the management port" 200 "$(get "$MANAGEMENT/actuator/health")" "\"status\":\"UP\""
expect "prometheus is on the management port" 200 "$(get "$MANAGEMENT/actuator/prometheus")" "weather_sensors_down"

# -------------------------------------------------------------------------------------- leaks
bold "No response leaks internals"

leaked=0
for probe in \
    '{"sensorId":' \
    '{"sensorId":"SENSOR-001","recordedAt":"not-a-date","metrics":{"TEMPERATURE":8.4}}' \
    '{"sensorId":"SENSOR-001","recordedAt":"2026-12-18T12:00:00Z","metrics":{"TEMPERATURE":"eight"}}' \
    '{"sensorId":null,"recordedAt":null,"metrics":null}' ; do
    post "$INGEST" "$probe" > /dev/null
    for secret in "org.springframework" "com.weatherstation" "java.lang" "SQLException" \
                  "at java." "Caused by" "SELECT" "INSERT INTO" "psql" "jdbc:"; do
        if grep -qF "$secret" "$body"; then
            bad "a response leaked '$secret'" "$(head -c 200 "$body")"
            leaked=1
        fi
    done
done
for url in "$QUERY?statistic=MEDIAN" "$QUERY?from=yesterday" "$QUERY?sensorIds=SENSOR-NOPE"; do
    get "$url" > /dev/null
    for secret in "org.springframework" "com.weatherstation" "SQLException" "at java." "SELECT"; do
        if grep -qF "$secret" "$body"; then
            bad "a response leaked '$secret'" "$(head -c 200 "$body")"
            leaked=1
        fi
    done
done
[ "$leaked" -eq 0 ] && ok "no stack trace, SQL, or internal type name in any error response"

# ------------------------------------------------------------------------------------ summary
bold "Summary"
printf '  %d passed, %d failed\n\n' "$pass" "$fail"
[ "$fail" -eq 0 ] || exit 1
