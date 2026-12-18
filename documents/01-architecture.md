# 01 — Architecture & Design

## 1. Stack

| Concern | Choice | Why |
|---|---|---|
| Language | Java 21 | Brief prefers Java. Built on JDK 22 with `maven.compiler.release=21`, which compiles against the **Java 21 API signatures** — a 22-only method cannot slip in unnoticed. Virtual threads (`spring.threads.virtual.enabled`) are the concrete reason for 21 over Boot's 17 baseline. |
| Framework | Spring Boot **3.5.16** (Web, Validation, Data JPA, Actuator) | Bean Validation and `@ControllerAdvice` give R10 cleanly; Actuator gives observability without hand-rolling it. 3.5.x over the current 4.x major by deliberate choice — DEC-014. |
| Database | PostgreSQL 16 | Real upserts (`ON CONFLICT`), covering indexes, honest query plans at volume. |
| Migrations | Flyway | Schema is versioned and reviewable — the reviewer reads the DDL, not a guess at what Hibernate generated. `ddl-auto=validate`. |
| Tests | JUnit 5, Testcontainers, RestAssured/MockMvc, AssertJ | Integration tests hit real Postgres so index and constraint behaviour is actually exercised. |
| Metrics | Micrometer + Actuator (Prometheus endpoint) | Standard, no extra infra needed to demo. |
| Local run | Docker Compose (Postgres + app) | One command for the reviewer. |

## 2. Layering

```
  HTTP
   │
   ├── web/          Controllers, request/response DTOs, @ControllerAdvice
   │                 Knows about HTTP. Knows nothing about JPA.
   ├── service/      IngestionService, QueryService, SensorHealthService
   │                 Business rules, validation beyond field-level, transactions.
   ├── domain/       Sensor, Reading, MetricType, Statistic
   │                 Entities and enums. No framework annotations beyond JPA.
   └── repository/   Spring Data interfaces + native aggregate query
                     Knows about SQL. Knows nothing about HTTP.
```

The rule we enforce: **entities never cross the controller boundary.** Controllers speak DTOs
only. This keeps the wire contract stable when the schema changes, and prevents accidental lazy
loading outside a transaction.

## 3. Data model

The central decision is **narrow (one row per metric reading)** rather than **wide (one row per
bundle with a nullable column per metric)**. See `03-decision-log.md` DEC-002 for the full
argument and the cost we accepted.

```sql
CREATE TABLE sensor (
    id                        BIGSERIAL PRIMARY KEY,
    external_id               VARCHAR(64)  NOT NULL UNIQUE,
    name                      VARCHAR(128),
    location                  VARCHAR(128),
    expected_interval_seconds INTEGER      NOT NULL,
    active                    BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at                TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE reading (
    id          BIGSERIAL        PRIMARY KEY,
    sensor_id   BIGINT           NOT NULL REFERENCES sensor(id),
    metric      VARCHAR(32)      NOT NULL,
    value       DOUBLE PRECISION NOT NULL,
    recorded_at TIMESTAMPTZ      NOT NULL,   -- when the sensor measured it
    received_at TIMESTAMPTZ      NOT NULL DEFAULT now(),  -- when we stored it

    CONSTRAINT ck_reading_metric CHECK (
        metric IN ('TEMPERATURE','HUMIDITY','PRESSURE','WIND_SPEED','RAINFALL')),
    CONSTRAINT ck_reading_value_finite CHECK (
        value <> 'NaN'::float8
        AND value <> 'Infinity'::float8
        AND value <> '-Infinity'::float8)
);

-- Dedup AND the per-sensor aggregate path, in one index (DEC-016).
CREATE UNIQUE INDEX uq_reading_dedup
    ON reading (sensor_id, metric, recorded_at) INCLUDE (value);

-- Serves "all sensors" queries, which cannot use the leading sensor_id column above.
CREATE INDEX idx_reading_metric_time
    ON reading (metric, recorded_at) INCLUDE (sensor_id, value);
```

Two index decisions changed once the schema was actually built, both recorded as DEC-016:

- **The unique constraint and the covering index became one object.** PostgreSQL allows
  `INCLUDE` columns on a unique index, and `ON CONFLICT` infers against its key columns, so a
  single index both enforces dedup and carries `value` in the leaf for index-only aggregate
  scans. Declaring them separately would maintain two near-identical B-trees on every write.
- **`DESC` was dropped.** It was cargo-culted from "latest first" thinking. These indexes serve
  *range* aggregates and PostgreSQL scans a B-tree in either direction at equal cost, so the
  modifier bought nothing. It would matter only for `ORDER BY ... DESC LIMIT n`, which this API
  does not have.

Why CHECK constraints when the application already validates:

- `ck_reading_value_finite` is the one that earns its place. PostgreSQL accepts `NaN` and orders
  it as equal to itself, and a **single** stored `NaN` makes every `SUM` and `AVG` over any
  range containing it return `NaN` — silent, retroactive corruption of query results from one
  bad row, reported by nothing. A test drops the constraint to demonstrate exactly that, then
  restores it.
- `ck_reading_metric` is defence in depth behind the enum, kept in step with it by a test that
  compares the enum constants against the live constraint definition in both directions.

### Why two timestamps

`recorded_at` is the sensor's own measurement time and is the dedup and query key.
`received_at` is ours. Separating them is what makes the offline-sensor backfill case work: a
sensor that was offline for six hours dumps readings with old `recorded_at` values and a fresh
`received_at`. Without the split we could not tell a backfill from a late-arriving duplicate, and
sensor-health checks would be wrong.

### Deduplication

`UNIQUE (sensor_id, metric, recorded_at)` plus `INSERT ... ON CONFLICT DO NOTHING`.

Ingestion is therefore **idempotent**: a sensor can replay the same payload any number of times
and the stored state is unchanged. The response reports `accepted` and `duplicatesIgnored` counts
so a client can distinguish "stored" from "already had it".

> **Challenge raised against the original brief we were given.** The initial framing was to
> "index the sensor id and value" for duplicate prevention. Indexing `value` is the wrong key:
> two genuine readings can share a value (8.4 °C at 09:00 and again at 09:05), so a uniqueness
> rule including `value` would either reject valid data or, combined with the timestamp, be
> redundant — the timestamp alone already makes the row unique. It also costs write throughput on
> an index no query uses, since no requirement filters by value. The dedup key is
> `(sensor_id, metric, recorded_at)`. Logged as DEC-004.

### Units

Stored in canonical SI-ish units, one per metric type, never mixed:

| Metric | Unit | Accepted range (validation) |
|---|---|---|
| `TEMPERATURE` | °C | −30 to 50 |
| `HUMIDITY` | % | 0 to 100 |
| `PRESSURE` | hPa | 850 to 1100 |
| `WIND_SPEED` | m/s | 0 to 120 |
| `RAINFALL` | mm | 0 to 500 |

Ranges are deliberately generous relative to Irish climate records — the goal is to reject
sensor faults (a stuck line reading −9999, a humidity of 500%), not to second-guess the weather.
The unit is returned on every query result so a UI never has to assume.

### Data retention

**Readings are retained for 35 days, after which they are deleted.** One configuration property
is the source of truth and everything else is derived from it:

```
weather.query.max-span-days   = 31        # from the brief (A4)
weather.retention.buffer-days = 4
weather.retention.days        = 35        # derived: max-span + buffer
```

Deriving rather than independently configuring matters: if the two numbers are set separately
they will eventually drift, and the day they do the service starts returning empty results for
ranges it claims to support.

**The horizon is enforced at both ends, not just in the cleanup job:**

| Boundary | Rule | Response |
|---|---|---|
| Query | `from` older than `now - 35d` | `400`, message naming the retention horizon |
| Ingest | `recorded_at` older than `now - 35d` | Rejected with reason `OUTSIDE_RETENTION_WINDOW` |
| Ingest | `recorded_at` more than 5 min in the future | Rejected with reason `TIMESTAMP_IN_FUTURE` |

Rejecting ingest below the horizon uses the same per-bundle rejection machinery as every other
validation failure (DEC-008), so in a batch backfill the in-window bundles still persist and the
client is told precisely which ones were too late. Accepting them instead would mean storing rows
that are unqueryable and that the cleanup job deletes on its next run.

**Consequence for scale.** Steady state is ~35 days × ~346k rows/day ≈ **12M rows, ~2.5 GB
including both indexes** — small enough to sit largely in page cache on a modest instance. The
worst-case query (all sensors, 31 days) therefore scans a **bounded, constant** dataset rather
than one that grows without limit. This is the single biggest reason the design does not need
partitioning or pre-computed rollups.

**Not implemented in this demo.** The deletion job itself is out of scope — see
`04-open-issues.md` OI-05. The *guards* are in scope, because without them the API would promise
something storage cannot deliver.

## 4. API surface

All under `/api/v1`.

### Ingest a single bundle
```
POST /api/v1/readings
{
  "sensorId": "SENSOR-001",
  "recordedAt": "2026-12-18T10:05:00Z",
  "metrics": { "TEMPERATURE": 8.4, "HUMIDITY": 81.0, "PRESSURE": 1012.3 }
}
→ 201 { "accepted": 3, "duplicatesIgnored": 0, "rejected": [] }
```

### Ingest a batch (offline backfill)
```
POST /api/v1/readings/batch
{ "readings": [ {bundle}, {bundle}, ... ] }   // bounded, see below
→ 207 { "accepted": 412, "duplicatesIgnored": 88, "rejected": [ {index, reason} ] }
```
Returns `207 Multi-Status` because a batch can be partially valid. Valid bundles are stored and
invalid ones are reported per-index — a single bad reading in a 500-item backfill must not
discard the other 499.

**Batch cap: 1,000 bundles per request.** Exceeding it is a `413` with a message stating the cap,
not a silent truncation. Unbounded dumps are out of scope (see `04-open-issues.md` OI-01).

**Body cap: 4 MiB per request**, enforced in two layers (DEC-022). A declared `Content-Length`
over the cap is refused without reading a byte; every body is then also read through a counting
stream that fails on the read crossing the limit. The second layer is the enforcement — the
first only makes the common case cheap and its error message exact. The cap and the batch limit
guard different things: the batch limit bounds the *work* a request causes, the byte cap bounds
the *memory needed to receive it*, which is spent before any bundle has been counted.

### Query
```
GET /api/v1/readings/query
      ?sensorIds=SENSOR-001,SENSOR-002   (optional; omitted = all sensors)
      &metrics=TEMPERATURE,HUMIDITY      (optional; omitted = all metrics)
      &statistic=AVG                     (optional; MIN|MAX|SUM|AVG, default AVG)
      &from=2026-12-11T00:00:00Z         (optional)
      &to=2026-12-18T00:00:00Z           (optional)

→ 200 {
  "from": "...", "to": "...", "statistic": "AVG",
  "results": [
    { "sensorId":"SENSOR-001", "metric":"TEMPERATURE",
      "statistic":"AVG", "value":8.42, "unit":"CELSIUS", "sampleCount":2016 }
  ]
}
```
The brief's example — "average temperature and humidity for sensor 1 in the last week" — is
`?sensorIds=SENSOR-001&metrics=TEMPERATURE,HUMIDITY&from=<7d ago>`.

Aggregation is a single grouped SQL query (`GROUP BY sensor_id, metric`), not N queries in a
loop. Rows are never loaded into the JVM to be aggregated there. This is asserted rather than
intended: a 500-sensor query is measured to issue the same number of JDBC statements as a
one-sensor query (F-14).

**As built, the behaviour the contract depends on:**

| Aspect | Behaviour | Why |
| --- | --- | --- |
| Window bounds | Half-open, `[from, to)` | Adjacent windows partition time, so a reading on a boundary is never counted twice (DEC-023) |
| Echoed `from`/`to` | Always present, truncated to the second | Most queries do not state a range; a caller cannot label a chart without knowing which window was answered (DEC-028) |
| Unknown sensor id | `404`, listing every unknown id | An empty result must mean one thing only (DEC-024) |
| Unknown metric / statistic | `400` naming the valid values | Dropping it would answer a narrower question than the one asked |
| Sensor with no data in range | Absent from `results` | It is a group with no rows; `sampleCount: 0` would imply we know it should have reported |
| `MIN` / `MAX` | Exact stored value | They select a reading a sensor really sent (DEC-025) |
| `AVG` / `SUM` | Rounded to 2 dp in SQL `numeric` | They compute a new number, and raw doubles print as `8.420000000000002` (DEC-025) |
| Filter lists | Bound as `text[]`, matched with `= ANY(?)` | One fixed statement, one reusable plan, and an empty list is a non-case (DEC-026) |
| `to` in the future | Accepted and echoed, not clamped | A client rounding to local end-of-day is legitimately ahead of UTC (DEC-027) |

Every result carries `unit` and `sampleCount`. `sampleCount` is the honesty check on the number
beside it: a sensor on a 5-minute cadence should contribute 288 readings a day, so a count of 12
says it was down for most of the window even though the average itself looks ordinary.

### Sensor health
```
GET /api/v1/sensors/health
→ { "checkedAt":"...", "summary":{"OK":497,"LATE":2,"DOWN":1},
    "sensors":[ {"sensorId":"SENSOR-013","status":"DOWN",
                 "lastSeenAt":"...","expectedIntervalSeconds":300,
                 "secondsSinceLastReading":4821} ] }
```

### Operational
`GET /actuator/health` (includes a custom `sensorFleet` indicator) and
`GET /actuator/prometheus`.

## 5. Sensor health model

Each sensor carries `expected_interval_seconds` (300 or 86400). A scheduled job classifies:

| Status | Condition |
|---|---|
| `OK` | last reading within `1.5 x` expected interval |
| `LATE` | within `3 x` expected interval |
| `DOWN` | beyond `3 x` expected interval |

The multiplier rather than a fixed threshold is what lets one rule cover both a 5-minute sensor
(DOWN after 15 min) and a 24-hour sensor (DOWN after 72 h) without special-casing.

Emitted as Micrometer gauges (`weather.sensors.down`, `weather.sensors.late`), surfaced through
the Actuator health indicator, and logged at WARN with the offending sensor IDs — which is what a
real alerting pipeline would scrape or match on.

## 6. Error handling

A single `@RestControllerAdvice` maps every failure to RFC 7807 `application/problem+json`, so
clients get one consistent error shape:

| Condition | Status |
|---|---|
| Field validation failure, bad enum, malformed timestamp | 400 |
| Date span < 1 day or > 31 days | 400 |
| `from` after `to` | 400 |
| `from` earlier than the 35-day retention horizon | 400, naming the horizon |
| Unknown sensor ID in a query | 404, listing every unknown id |
| Unknown metric or statistic in a query | 400, naming the valid values |
| Query parameter of the wrong type | 400, naming the parameter and the expected format |
| Batch over the cap | 413 |
| Body over 4 MiB, declared or chunked | 413 |
| Batch partially valid | 207 |
| Anything unhandled | 500, with a correlation ID logged and returned, never a stack trace |

Stack traces and SQL text are never returned to the caller.
