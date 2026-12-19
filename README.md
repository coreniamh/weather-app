# Weather Sensor Service

A REST API that ingests weather metrics from a fleet of sensors and answers aggregate queries
over them.

> **Status: complete for the scope below.** Readings can be submitted singly or in batches, with
> validation, idempotency and RFC 7807 errors; queried for MIN/MAX/SUM/AVG over a date range; and
> the fleet reports its own health as OK/LATE/DOWN, with Prometheus gauges. See
> [documents/DESIGN.md](documents/DESIGN.md) for the reasoning,
> [documents/MILESTONES.md](documents/MILESTONES.md) for how it was built and validated, and
> [What is not done yet](#what-is-not-done-yet) below.

## Requirements

- JDK 21 or newer (built and tested on 22; compiled with `--release 21`)
- Docker — required both to run the database and to run the tests (the tests use real PostgreSQL, not H2)

Maven is not required; the project ships a wrapper (`./mvnw`).

## Running it

```bash
docker compose up --build
```

Then, to see it actually working — this seeds a day of readings and runs the brief's own example
query against them:

```bash
./scripts/demo.sh
```

It prints the headline query returning real averages with units and sample counts, the same window
as MIN/MAX/SUM, an idempotent replay, a range refused for falling outside retention, and a 404 for
an unknown sensor. Every timestamp in it is generated relative to now, so it works whenever it is
run.

Or check liveness directly:

```bash
curl localhost:9090/actuator/health   # actuator is on its own port, not 8080
# {"status":"UP", ...}
```

Compose starts PostgreSQL first and waits for it to report healthy before starting the
application, so there is no startup race.

To stop and discard the database volume:

```bash
docker compose down -v
```

### Running the app outside Docker

Start just the database, then run the app from source:

```bash
docker compose up -d postgres
./mvnw spring-boot:run
```

Connection settings are overridable by environment variable: `DB_HOST`, `DB_PORT`, `DB_NAME`,
`DB_USER`, `DB_PASSWORD` (defaults in [application.yml](src/main/resources/application.yml)).

## Tests

> **Read this first if you use Colima, Podman or Rancher rather than Docker Desktop.**
> Testcontainers looks for `/var/run/docker.sock` and does not read your active `docker context`,
> so `./mvnw verify` fails with *"Could not find a valid Docker environment"* even though
> `docker info` works. Export these first:
>
> ```bash
> export DOCKER_HOST="unix://$HOME/.colima/default/docker.sock"   # adjust for your runtime
> export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
> ```
>
> Deliberately not committed: a hardcoded socket path would break Docker Desktop users, trading
> one broken setup for another. CI runs without it, on a machine with the default socket
> ([ci.yml](.github/workflows/ci.yml)).

```bash
./mvnw verify
```

Integration tests start a real PostgreSQL via Testcontainers. They do **not** use H2: this design
leans on `ON CONFLICT` upserts, covering indexes and concurrent-insert behaviour, none of which
H2 reproduces faithfully, so an H2-green suite would prove nothing about the most likely bugs.

## Endpoints

| Endpoint | Status |
|---|---|
| `POST /api/v1/readings` | Available |
| `POST /api/v1/readings/batch` | Available |
| `GET /actuator/health` | Available **on port 9090**, with component details |
| `GET /actuator/prometheus` | Available **on port 9090** |
| `GET /api/v1/readings/query` | Available |
| `GET /api/v1/sensors/health` | Available |

### Submitting a reading

A station sends one sensor, one instant, and whatever metrics it managed to read:

```bash
# The timestamp is generated, not written in: a reading older than the 35-day retention horizon
# is refused, so a literal date pasted from a README eventually stops working.
NOW=$(date -u '+%Y-%m-%dT%H:%M:%SZ')

curl -X POST localhost:8080/api/v1/readings \
  -H 'Content-Type: application/json' \
  -d '{"sensorId":"SENSOR-001",
       "recordedAt":"'"$NOW"'",
       "metrics":{"TEMPERATURE":8.4,"HUMIDITY":81.0,"PRESSURE":1012.3}}'

# 201 {"accepted":3,"duplicatesIgnored":0,"rejectedCount":0,"rejected":[]}
```

Send it again and nothing changes — ingestion is idempotent on
`(sensor, metric, recordedAt)`:

```bash
# 200 {"accepted":0,"duplicatesIgnored":3,"rejectedCount":0,"rejected":[]}
```

A backfill from a sensor that was offline goes to `/batch`, up to 1000 bundles per request.
Valid bundles are stored even when others are not — one bad reading in a 500-item dump does not
discard the rest:

```bash
# 207 {"accepted":49,"duplicatesIgnored":0,"rejectedCount":1,
#      "rejected":[{"index":23,"sensorId":"SENSOR-NOPE","metric":null,
#                   "reason":"UNKNOWN_SENSOR","detail":"..."}]}
```

The status code says what happened: **201** stored something new, **200** everything was already
held, **207** partly stored, **400** nothing was usable, **413** batch or body too large.

The ingestion body has the same shape at every status, which is why it is the one error in the
service that is **not** `application/problem+json` — it is a per-item report, not a single problem
with the request. `rejectedCount` is authoritative; `rejected` is truncated past 100
examples.

A bundle must name each metric once, whatever the casing. `{"TEMPERATURE":8.4,
"temperature":22.1}` is refused rather than merged: two contradictory readings for one instant
give no basis for choosing, and an earlier version silently kept one and reported the other as a
duplicate.

A request body over 4 MiB is refused whether or not it declares its length: a chunked upload is
counted as it arrives and cut off mid-stream, so a 50 MiB dump is rejected after about a quarter
of a second with most of it never transmitted.

Valid metrics are `TEMPERATURE`, `HUMIDITY`, `PRESSURE`, `WIND_SPEED`, `RAINFALL`. Timestamps
need an explicit offset — a reading with no zone is rejected rather than assumed to be UTC,
because the timestamp is the deduplication key.

## Design

Full reasoning lives in [documents/DESIGN.md](documents/DESIGN.md). The decisions most worth
knowing up front:

- **Readings are stored one row per sensor/metric/timestamp**, not one row per payload bundle.
  Sensors send partial bundles and queries select individual metrics, so the narrow model keeps
  both clean — at roughly 4x the row count, which the volume comfortably absorbs.
- **Deduplication keys on `(sensor_id, metric, recorded_at)`.** Ingestion is idempotent via
  `ON CONFLICT DO NOTHING`, so a sensor replaying a cached payload is a no-op rather than an
  error — which is what the offline-backfill case actually needs. Proven by a test in which ten
  threads race to insert the same reading and exactly one row results, with no exception
  reaching any caller.
- **The dedup constraint and the aggregate covering index are the same index.** A unique index
  with `INCLUDE (value)` enforces idempotency and serves per-sensor aggregates as index-only
  scans, rather than maintaining two B-trees over the same columns.
- **NaN is refused at the column, not just in code.** One stored `NaN` would make every `SUM`
  and `AVG` over any range containing it return `NaN` — silent, retroactive corruption that
  nothing would report.
- **Ingestion validates the whole request before writing any of it.** Nothing invalid reaches
  SQL, so there is nothing to roll back and the survivors go in as one batched statement.
- **A repeated JSON key is an error.** `{"TEMPERATURE":8.4,"TEMPERATURE":22.1}` has no correct
  reading, and silently keeping the last would discard a real measurement.
- **Errors are RFC 7807 and never leak internals.** No stack trace, SQL or type name reaches a
  caller; a 500 carries a correlation id that ties it to the log. Asserted by a test that fires
  nine hostile payloads and greps every response.
- **Two timestamps per reading.** `recorded_at` is the sensor's measurement time;
  `received_at` is ours. Without the split, a legitimate backfill is indistinguishable from a
  late duplicate, and a sensor dumping six-hour-old data would look healthy.
- **Plain PostgreSQL, not a time-series database.** ~1 write/sec and a bounded working set do
  not justify the extra dependency. The condition that would change this is written down.
- **35-day retention, derived from the 31-day maximum query span** and enforced at both the
  query and ingest boundaries, so storage policy and API contract cannot drift apart.

## Querying

```bash
# The brief's example: average temperature and humidity for one sensor over the last week.
# `./scripts/demo.sh` runs this against seeded data if you want numbers rather than an empty set.
WEEK_AGO=$(date -u -v-7d '+%Y-%m-%dT%H:00:00Z' 2>/dev/null || date -u -d '7 days ago' '+%Y-%m-%dT%H:00:00Z')

curl --get localhost:8080/api/v1/readings/query \
  --data-urlencode "sensorIds=SENSOR-001" \
  --data-urlencode "metrics=TEMPERATURE,HUMIDITY" \
  --data-urlencode "from=$WEEK_AGO"
```

The response below shows the shape, with the dates it happened to be run on:

```json
{
  "from": "2026-12-11T12:00:00Z",
  "to": "2026-12-18T12:00:00Z",
  "statistic": "AVG",
  "results": [
    { "sensorId": "SENSOR-001", "metric": "HUMIDITY", "statistic": "AVG",
      "value": 72.0, "unit": "PERCENT", "sampleCount": 3 },
    { "sensorId": "SENSOR-001", "metric": "TEMPERATURE", "statistic": "AVG",
      "value": 8.53, "unit": "CELSIUS", "sampleCount": 3 }
  ]
}
```

Every parameter is optional. Omit `sensorIds` or `metrics` for all of them, `statistic` for
`AVG`, and the range for the trailing 24 hours. `statistic` is one of `MIN`, `MAX`, `SUM`, `AVG`.

A few behaviours are worth knowing before calling it:

- **The window is half-open**, `[from, to)`. A reading at exactly `to` belongs to the next
  window, so paging a month day by day cannot count a midnight reading twice.
- **`from` and `to` are always echoed**, because most queries do not state them and a chart cannot
  be labelled without knowing which window was answered. A window the service defaults is truncated
  to the second, so two default queries are comparable; a window you supply is echoed exactly as
  sent, down to the nanosecond, and answered as drawn.
- **The one-day-to-31-day rule is checked at second resolution**, so `from=<now minus 1 day>`
  carrying milliseconds is not refused for spanning 1439 minutes. Only the check rounds: rounding
  the window itself would drop a reading at `.500` from a window ending at `.600`, or overlap the
  next window a UI pages to.
- **An unknown sensor id is a `404`, not an empty `200`.** "No such sensor" and "that sensor
  reported nothing" are different facts and the API keeps them apart — otherwise a mistyped id
  renders as a confident, empty chart. The same reasoning makes a range older than the 35-day
  retention horizon a `400` naming the horizon, rather than an empty result.
- **`MIN` and `MAX` are exact; `AVG` and `SUM` are rounded to 2 dp.** The first two select a
  reading a sensor really sent, so rounding them would misreport a measurement. The second two
  compute a new number, where an unrounded double prints as `8.420000000000002`.
- **`sampleCount` is the honesty check on the value beside it.** A sensor on a 5-minute cadence
  should contribute 288 readings a day; a count of 12 says it was down for most of the window,
  even though the average itself looks perfectly ordinary.

The span must be between 1 and 31 days — a 12-hour or 60-day range is a `400` naming the actual
span.

## Fleet health

The brief's "a sensor is down and we have not received the expected data" case. Each sensor
carries its own expected reporting interval — 5 minutes for 300 of them, 24 hours for the other
200 — so health is judged per sensor rather than against one fleet-wide timeout:

```bash
curl localhost:8080/api/v1/sensors/health
```

```json
{
  "checkedAt": "2026-12-19T10:58:55Z",
  "summary": { "OK": 1, "LATE": 1, "DOWN": 498 },
  "sensors": [
    { "sensorId": "SENSOR-002", "name": "Weather Station 2", "location": "Galway",
      "status": "LATE", "lastReadingAt": "2026-12-19T10:50:00Z",
      "expectedIntervalSeconds": 300, "secondsSinceLastReading": 535 },
    { "sensorId": "SENSOR-003", "name": "Weather Station 3", "location": "Limerick",
      "status": "DOWN", "expectedIntervalSeconds": 300 }
  ]
}
```

- **Late is 1.5x the interval, down is 3x.** One missed report is a dropped packet; three is an
  outage. A sensor that has never reported is DOWN, not OK.
- **It is always `200`, even when the whole fleet is down.** A sensor failing is this endpoint
  working. A `503` would conflate "the fleet has a problem" with "this service has a problem",
  leaving a poller unable to tell an outage from a flat battery in Galway.
- **Only LATE and DOWN sensors are listed**, since 497 healthy rows would bury the three that
  need attention; the summary carries the totals. `?includeOk=true` returns everything, for a UI
  drawing the full fleet.
- **The same three counts are Prometheus gauges** — `weather_sensors_ok`, `weather_sensors_late`,
  `weather_sensors_down` on port 9090 — so the alert rule is `weather_sensors_down > 0` and no
  scheduler of ours has to exist. Alerting is Prometheus's job, and a gauge read on scrape cannot
  drift from what the endpoint reports.

## Attacking it

Every break-test case from every milestone, fired at a running stack:

```bash
docker compose up -d --build
./scripts/adversarial.sh        # 46 cases; exits non-zero on the first failure
```

It covers malformed and oversized bodies, values a sensor should never send, duplicate and
contradictory metrics, every date-range rule, SQL injection through both filter parameters, a
10,000-character sensor id, the management-port boundary, and a sweep asserting that no error
response contains a stack trace, SQL or an internal type name.

The suite already asserts most of this, but through MockMvc, which never crosses a socket — so it
cannot see the body-counting filter, the container's own request limits, or that actuator really
is absent from port 8080. This runs the same cases against the deployed image, and CI runs it on
every push.

## Measuring it at volume

`./scripts/demo.sh` shows the API working. `./scripts/scale-test.sh` answers a different question:
how it behaves against a full retention window.

```bash
./scripts/scale-test.sh        # 35 days, ~12.1M rows; several minutes
./scripts/scale-test.sh 7      # a quicker look
SKIP_LOAD=1 ./scripts/scale-test.sh   # re-measure a table already loaded
```

It loads the fleet's real traffic mix straight in SQL, vacuums, then reports table and index sizes,
`EXPLAIN (ANALYZE, BUFFERS)` for seven query shapes, p50/p95 over twenty runs each, and what
happens when each index is dropped — inside transactions that are rolled back, so it cannot leave
the database without its indexes. It finishes by measuring ingest throughput through the real API
against the loaded table.

It deletes every reading, so it is a tool rather than part of the demo.
[documents/MILESTONES.md](documents/MILESTONES.md) records what it found, including the one query
that takes five seconds and why.

## What is not done yet

The brief asks that incomplete parts be named. These are deliberate scope decisions, each with
the design we would have used noted in
[documents/DESIGN.md](documents/DESIGN.md):

- Unbounded batch dumps (streaming or chunked ingest)
- Admin correction or deletion of corrupted readings
- Authentication and per-sensor credentials
- Rate limiting
- The retention cleanup job (the guards *are* built)
- Pre-computed rollups and table partitioning
- Runtime sensor registration
