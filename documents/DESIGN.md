# Design

A service that ingests weather metrics from 500 third-party stations and answers aggregate
queries over them. This document covers the decisions a reader needs;
[MILESTONES.md](MILESTONES.md) covers how it was built and how each stage was validated. The
reasoning behind every decision and the full break-test register are in git history
(`git log -- documents/`).

## Reading the brief

Two statements in the brief contradict each other: the service "should return the average value",
and the query defines "the statistic for the metric: min, max, sum or average". Resolved by making
`statistic` a parameter defaulting to `AVG`, which satisfies both and makes the brief's own example
work with nothing specified.

"The latest data" is taken as a trailing 24 hours. "Between one day and a month" is taken as a span
of 1 to 31 days inclusive — 31 rather than a calendar month so the rule does not depend on which
month the query lands in. A half-supplied range is completed rather than refused: `from` only runs
to now, `to` only runs back a day.

Volume, from the stated fleet: 300 sensors at 5-minute intervals plus 200 daily is 86,600 bundles
a day, about 346,000 metric rows. Unbounded that is 126M rows a year; with retention it settles at
roughly 12M rows and 2.5 GB including indexes.

## Data model

One row per sensor, metric and instant — not one row per bundle with five nullable columns.

```sql
CREATE TABLE reading (
    id          BIGSERIAL        PRIMARY KEY,
    sensor_id   BIGINT           NOT NULL REFERENCES sensor (id),
    metric      VARCHAR(32)      NOT NULL,
    value       DOUBLE PRECISION NOT NULL,
    recorded_at TIMESTAMPTZ      NOT NULL,
    received_at TIMESTAMPTZ      NOT NULL DEFAULT now()
);

CREATE UNIQUE INDEX uq_reading_dedup
    ON reading (sensor_id, metric, recorded_at) INCLUDE (value);
CREATE INDEX idx_reading_metric_time
    ON reading (metric, recorded_at) INCLUDE (sensor_id, value);
CREATE INDEX idx_reading_sensor_time
    ON reading (sensor_id, recorded_at DESC);
```

A wide bundle table would mean a nullable column per metric, a sparse table for stations that
report three of five, and a schema migration over millions of rows every time a metric is added.
The narrow table makes "what was the average temperature" a filter rather than a column choice,
and adding a metric a one-line constraint change.

`value` rides along in the unique index via `INCLUDE`, so one index object both enforces
deduplication and serves aggregate queries from the index alone. Two separate objects would be two
sets of writes on a table taking 346,000 inserts a day.

The third index is the one concession to that write cost. Sensor health asks a question no other
query asks — "when did each sensor last report" — and a grouped `max(recorded_at)` cannot be
answered from an index in PostgreSQL, which has no loose index scan, so it read all 12M rows to
produce 500 numbers. `idx_reading_sensor_time` turns that into 500 descending index probes. It is
a deliberate trade: a third B-tree to maintain on every insert, bought for a read path that runs
on every Prometheus scrape. The alternative — a `last_reading_at` column on `sensor`, updated on
ingest — moves the cost to the write path and couples ingestion to health, which is worse for a
service whose write volume is fixed and whose scrape frequency is not.

## The decisions that matter

**Deduplication keys on `(sensor_id, metric, recorded_at)`.** The original instruction was to index
the sensor id and the value. Value is wrong in a dedup key: two genuine readings routinely share
one — 8.4 °C at 09:00 and again at 09:05 — so keying on it discards real data, and with a timestamp
in the key it is redundant anyway. `metric` has to be in the key because one bundle produces five
rows sharing a sensor and an instant. Enforced by the database, not by a read-then-write check in
the application, which would race under concurrent delivery. Verified by a ten-thread test that
inserts the same reading simultaneously and asserts exactly one row and no escaping exception.

**Two timestamps.** `recorded_at` is when the sensor measured; `received_at` is when we stored it.
A station that was offline for a week and dumps its cache today has a `received_at` of now and a
`recorded_at` of last week. Deduplication and queries key off `recorded_at`; sensor health keys off
it too, so a stale backfill proves the sensor is talking again without claiming it is up to date.

**Retention is derived, not configured.** Readings older than 35 days — the 31-day maximum query
span plus four days of slack — are unreachable by any legal query. `WeatherProperties` exposes no
retention setting: `retentionDays()` returns `maxSpanDays + bufferDays`, so the two cannot drift.
A query starting before that horizon is a 400 naming the horizon, including one that straddles it.
This is the most important behaviour in the service: without the guard, a query for six months ago
returns `[]`, which is indistinguishable from "that sensor reported nothing" — a wrong answer that
looks like a correct one. A range straddling the horizon is refused rather than answered from the
part still held, because a partial answer presented as complete is the same failure, quieter.

**An empty result set means exactly one thing.** Every other way a query could come back empty is
an error: an unknown sensor id is a 404 listing each one, a range past the horizon is a 400, an
unrecognised metric or statistic is a 400 naming the valid values. What remains — an empty
`results` array — can only mean those sensors genuinely reported nothing, which is what makes the
response safe for a UI to render. A mistyped sensor id otherwise draws a confident, empty chart.

**Contradictory readings are rejected, never merged.** If one request carries the same sensor,
metric and instant twice with different values, all of them are rejected. Both halves of this took
two attempts. Strict JSON duplicate-key detection compares raw keys while metric names parse
case-insensitively, so `{"TEMPERATURE":8.4,"temperature":22.1}` passed the guard and collided only
after normalisation; and once that was fixed within a bundle, two *bundles* in one batch could
still collide. Both times the second row hit `ON CONFLICT DO NOTHING` and a real reading was
destroyed and reported as an idempotent replay — inflating the counter an operator reads as
"sensors are retrying". Identical values across bundles remain an ordinary duplicate, because
resending is how an interrupted backfill resumes. Rejecting rather than picking, since
last-write-wins would make the stored value depend on array order.

**The status code says what happened.** 201 stored something new, 200 everything was already held,
207 partly stored, 400 nothing was usable. A batch is not pass or fail: one bad reading in a
500-item backfill must not discard the other 499, and the client needs to tell "you already had
this" from "I stored this" when resuming. The ingestion body is the one error *the service*
produces that is not RFC 7807 — it is a per-item report with the same shape at every status, and
forcing it into a `ProblemDetail` would make clients parse two shapes depending on how many items
failed.

There is a second exception the service does not control. A request whose URI exceeds the
container's header limit — a 10,000-character sensor id, say — is refused by Tomcat before the
dispatcher runs, so `@RestControllerAdvice` never sees it and the body is Tomcat's HTML. Raising
the limit would only move the boundary while accepting larger abuse. What is asserted instead is
that the refusal is clean: `scripts/adversarial.sh` checks the response names no server, no
version and no stack.

**Aggregates are one grouped SQL statement.** Filter lists bind as `text[]` matched with
`= ANY(?)`, so the SQL text never varies with user input — one statement to review rather than a
family generated at runtime, one reusable query plan, and an empty list is a non-case rather than
the syntax error `IN ()` would be. The only interpolated token is the aggregate function name,
taken from an enum constant parsed upstream, so four strings can ever reach it. Not N+1 — asserted,
not intended: a JDBC proxy counts statements and a 500-sensor query costs the same as a one-sensor
query.

**`MIN`/`MAX` are exact; `AVG`/`SUM` are rounded to 2 dp in SQL.** The first two select a reading a
sensor really sent, so rounding them misreports a measurement. The second two compute a new number,
where a raw double prints as `8.420000000000002`. Rounding happens in `numeric`, which rounds in
the base the decimal places are expressed in.

**Sensor health is computed on demand.** `OK`/`LATE`/`DOWN` at 1.5× and 3× each sensor's own
expected interval, so one rule covers a 5-minute station and a daily one. There is no scheduled
job: the cache it would feed avoids work that costs very little — a `LEFT JOIN LATERAL` probing
one index per sensor, 500 probes with no heap fetches — while adding a background thread whose
failure mode is worse than the problem, since a dead
scheduler serves a stale cache that looks healthy and the first symptom of broken alerting is no
alerts. The Prometheus scrape is already a heartbeat, so gauges are bound to functions. There is
no `sensorFleet` Actuator indicator either: `/actuator/health` decides whether an orchestrator
keeps an instance in rotation, and a flat battery in Galway should not take the service out of
service.

Each gauge is evaluated independently, so a scrape costs three of those queries rather than one.
Collapsing them would mean caching a snapshot, which reintroduces exactly the staleness the
scheduler was rejected for. A test pins the number at three so the claim cannot drift from the
code.

On a cold fleet every sensor reads `DOWN`, because a sensor that has never reported is not `OK`
and reporting it as such would be the one failure this endpoint exists to catch. The consequence
is that `weather_sensors_down > 0` fires immediately on a fresh deployment and keeps firing until
every station has checked in. In production the alert rule carries a `for:` duration, which is
where that belongs; a distinct `NEVER_REPORTED` status would also work and was not built.

**JPA manages the sensor register; readings are SQL.** 500 mutable rows with identity and lifecycle
are what an ORM is good at. An append-only time series written in batches and read only as
aggregates is not. The boundary falls on what each is good for rather than on a preference.

## API

| | |
|---|---|
| `POST /api/v1/readings` | one bundle |
| `POST /api/v1/readings/batch` | up to 1,000 bundles, 4 MiB |
| `GET /api/v1/readings/query` | `sensorIds`, `metrics`, `statistic`, `from`, `to` — all optional |
| `GET /api/v1/sensors/health` | fleet status, `?includeOk=true` for all 500 |

Actuator is on port 9090, not 8080. Authentication is out of scope, so a port boundary does the
work instead: production does not publish 9090, which makes health details and the whole metric set
unreachable from outside while staying available inside the network. It needs no credentials to
enforce and does not stop being correct because authentication was never built.

The query window is half-open, `[from, to)`, so paging a month day by day cannot count a midnight
reading twice. `from` and `to` are always echoed, truncated to the second, because most queries do
not state them. Every result carries `unit` and `sampleCount` — a sensor on a 5-minute cadence
should contribute 288 readings a day, so a count of 12 says it was down for most of the window even
though the average looks ordinary.

## Testing

154 tests against real PostgreSQL via Testcontainers, never H2: this design leans on `ON CONFLICT`
upserts, covering indexes, concurrent-insert behaviour and NaN handling, which are precisely what
H2 does not reproduce, so an H2-green suite would prove nothing about the likely bugs.

Each milestone ended with a deliberate attempt to break what had just been built. That found, among
others: a single NaN poisoning every aggregate over its range (now refused at the column); two
instants 400 ns apart silently merging; a `.formatted` precedence bug that printed the caller's own
input as the system default; and both halves of the contradictory-reading bug above. Where
behaviour is odd but intended it is pinned by a characterisation test rather than left to be
rediscovered. [MILESTONES.md](MILESTONES.md) records what each stage's attempt turned up,
including the one bug that got past it.

## Not done

Deliberate, with the intended approach recorded in git history: the retention cleanup job (both
guards are built), unbounded streaming ingest beyond the 1,000-bundle cap, an admin endpoint to
correct or delete readings, authentication and per-sensor credentials, rate limiting, table
partitioning, and runtime sensor registration.

**Pre-computed rollups are the one of those with a measured case for them.** `scripts/scale-test.sh`
loads a full 35-day retention window — 12.1M rows — and measures the plans; see
[MILESTONES.md](MILESTONES.md) for the numbers. Everything scoped by sensor answers in single-digit
milliseconds from the index alone with `Heap Fetches: 0`, but the widest legal query — every
sensor and every metric over 30 days — takes about five seconds at p50. That is the limit of this design, it is a read path a UI would
reach for, and a rollup table keyed on `(sensor, metric, day)` is the answer. Not built, now
quantified rather than suspected.

Known gaps rather than choices: the mutating tests are safe only while surefire runs serially, and
the scale figures come from one laptop under Colima rather than from production-shaped hardware.
