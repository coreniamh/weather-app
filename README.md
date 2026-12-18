# Weather Sensor Service

A REST API that ingests weather metrics from a fleet of sensors and answers aggregate queries
over them.

> **Status: M2 complete (ingestion API).** Readings can be submitted singly or in batches, with
> validation, idempotency and RFC 7807 errors. The **query** endpoint — the aggregate the brief
> is really about — arrives in M3. See
> [documents/02-implementation-plan.md](documents/02-implementation-plan.md) for the milestone
> plan and [What is not done yet](#what-is-not-done-yet) below.

## Requirements

- JDK 21 or newer (built and tested on 22; compiled with `--release 21`)
- Docker — required both to run the database and to run the tests ([why](documents/03-decision-log.md) — DEC-011)

Maven is not required; the project ships a wrapper (`./mvnw`).

## Running it

```bash
docker compose up --build
```

Then:

```bash
curl localhost:8080/actuator/health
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

```bash
./mvnw verify
```

Integration tests start a real PostgreSQL via Testcontainers. They do **not** use H2: this design
leans on `ON CONFLICT` upserts, covering indexes and concurrent-insert behaviour, none of which
H2 reproduces faithfully, so an H2-green suite would prove nothing about the most likely bugs.

### If you use Colima, Podman, or Rancher rather than Docker Desktop

Testcontainers looks for `/var/run/docker.sock` and does not read your active `docker context`,
so it will fail with *"Could not find a valid Docker environment"* even though `docker info`
works. Point it at your socket:

```bash
export DOCKER_HOST="unix://$HOME/.colima/default/docker.sock"   # adjust for your runtime
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
```

This is deliberately not committed to the repo — a hardcoded socket path would break Docker
Desktop users, trading one broken setup for another.

## Endpoints

| Endpoint | Status |
|---|---|
| `POST /api/v1/readings` | Available |
| `POST /api/v1/readings/batch` | Available |
| `GET /actuator/health` | Available |
| `GET /actuator/prometheus` | Available |
| `GET /api/v1/readings/query` | M3 |
| `GET /api/v1/sensors/health` | M4 |

### Submitting a reading

A station sends one sensor, one instant, and whatever metrics it managed to read:

```bash
curl -X POST localhost:8080/api/v1/readings \
  -H 'Content-Type: application/json' \
  -d '{"sensorId":"SENSOR-001",
       "recordedAt":"2026-12-18T10:05:00Z",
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

A request body over 4 MiB is refused whether or not it declares its length: a chunked upload is
counted as it arrives and cut off mid-stream, so a 50 MiB dump is rejected after about a quarter
of a second with most of it never transmitted.

Valid metrics are `TEMPERATURE`, `HUMIDITY`, `PRESSURE`, `WIND_SPEED`, `RAINFALL`. Timestamps
need an explicit offset — a reading with no zone is rejected rather than assumed to be UTC,
because the timestamp is the deduplication key.

## Design

Full reasoning lives in [documents/](documents/). The decisions most worth knowing up front:

- **Readings are stored one row per sensor/metric/timestamp**, not one row per payload bundle.
  Sensors send partial bundles and queries select individual metrics, so the narrow model keeps
  both clean — at roughly 4x the row count, which the volume comfortably absorbs. (DEC-002)
- **Deduplication keys on `(sensor_id, metric, recorded_at)`.** Ingestion is idempotent via
  `ON CONFLICT DO NOTHING`, so a sensor replaying a cached payload is a no-op rather than an
  error — which is what the offline-backfill case actually needs. Proven by a test in which ten
  threads race to insert the same reading and exactly one row results, with no exception
  reaching any caller. (DEC-004)
- **The dedup constraint and the aggregate covering index are the same index.** A unique index
  with `INCLUDE (value)` enforces idempotency and serves per-sensor aggregates as index-only
  scans, rather than maintaining two B-trees over the same columns. (DEC-016)
- **NaN is refused at the column, not just in code.** One stored `NaN` would make every `SUM`
  and `AVG` over any range containing it return `NaN` — silent, retroactive corruption that
  nothing would report. (DEC-017)
- **Ingestion validates the whole request before writing any of it.** Nothing invalid reaches
  SQL, so there is nothing to roll back and the survivors go in as one batched statement.
  (DEC-018)
- **A repeated JSON key is an error.** `{"TEMPERATURE":8.4,"TEMPERATURE":22.1}` has no correct
  reading, and silently keeping the last would discard a real measurement. (DEC-019)
- **Errors are RFC 7807 and never leak internals.** No stack trace, SQL or type name reaches a
  caller; a 500 carries a correlation id that ties it to the log. Asserted by a test that fires
  nine hostile payloads and greps every response. (DEC-021)
- **Two timestamps per reading.** `recorded_at` is the sensor's measurement time;
  `received_at` is ours. Without the split, a legitimate backfill is indistinguishable from a
  late duplicate, and a sensor dumping six-hour-old data would look healthy. (DEC-007)
- **Plain PostgreSQL, not a time-series database.** ~1 write/sec and a bounded working set do
  not justify the extra dependency. The condition that would change this is written down. (DEC-003)
- **35-day retention, derived from the 31-day maximum query span** and enforced at both the
  query and ingest boundaries, so storage policy and API contract cannot drift apart. (DEC-012)

## What is not done yet

The brief asks that incomplete parts be named. Beyond the milestones still to come, these are
deliberate scope decisions, each recorded with the design we would have used in
[documents/04-open-issues.md](documents/04-open-issues.md):

| | |
|---|---|
| Unbounded batch dumps (streaming / chunked ingest) | OI-01 |
| Admin correction or deletion of corrupted readings | OI-02 |
| Authentication and per-sensor credentials | OI-03 |
| Rate limiting | OI-04 |
| The retention cleanup job (the guards *are* built) | OI-05 |
| Pre-computed rollups | OI-06 |
| Table partitioning | OI-07 |
| Runtime sensor registration | OI-08 |
