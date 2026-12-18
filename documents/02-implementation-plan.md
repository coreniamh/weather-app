# 02 — Implementation Plan

## Working method

Every milestone runs the same five-step loop. Step 4 is the one that is usually skipped and is
the reason this plan exists in writing.

1. **Read** — re-read the requirement and the code already written. State what exists now.
2. **Plan** — write down what this milestone adds and what "done" means, before writing code.
3. **Build** — implement it.
4. **Break** — deliberately attack the code just written, using the adversarial cases listed in
   the milestone. Anything that breaks is either fixed now or logged in `04-open-issues.md`.
   **No milestone is complete while an unrecorded failure exists.**
5. **Reflect & align** — update `03-decision-log.md` with decisions made, `04-open-issues.md`
   with what we found, and `05-ai-collaboration-log.md` with where AI output was wrong or was
   challenged. Then commit.

**Exit gate (every milestone):** `mvn verify` green, docs updated in the same commit as the code,
open issues logged. A milestone is not "done" because the code runs — it is done when the Break
step has been attempted and its results are written down.

---

## M0 — Scaffold, tooling, and the documentation spine

**Goal:** the reviewer can clone and run one command, and the decision record exists from commit 1.

**Build**
- Maven project, Spring Boot 3.x, Java 21 release target.
- Packages: `web`, `service`, `domain`, `repository`, `config`.
- `docker-compose.yml` — Postgres 16 + app.
- `.gitignore` — must include `*.pdf` (the challenge brief is the hiring company's material and
  R13 forbids referencing them in a public repo).
- Flyway wired, `spring.jpa.hibernate.ddl-auto=validate`.
- Actuator on, `/actuator/health` reachable.
- `documents/` committed with 00–05 in place.
- README skeleton.

**Validate**
- `mvn clean verify` passes on an empty test suite.
- `docker compose up` → `curl localhost:8080/actuator/health` returns `{"status":"UP"}`.
- `git status` shows no PDF staged.

**Break**
- Stop Postgres, start the app: does it fail with a readable message, or hang silently?
- Corrupt a Flyway migration checksum: does startup fail loudly rather than drift?

**Risk:** none material. This milestone exists so that nothing later is blocked on setup.

---

## M1 — Domain model, schema, and persistence

**Goal:** the schema from `01-architecture.md` exists, is versioned, and enforces dedup at the
database level.

**Build**
- `MetricType` enum with unit and valid range per constant.
- `Statistic` enum (`MIN`, `MAX`, `SUM`, `AVG`).
- `Sensor` and `Reading` entities.
- Flyway `V1__baseline.sql`: both tables, the unique constraint, both covering indexes.
- Flyway `V2__seed_sensors.sql`: 500 sensors (300 at 300 s, 200 at 86400 s) so the fleet exists
  before any reading does.
- Repositories; a custom upsert using `ON CONFLICT ... DO NOTHING`.

**Validate**
- Testcontainers integration test: insert a reading, read it back.
- Insert the same `(sensor, metric, recorded_at)` twice → one row, no exception thrown.
- `ddl-auto=validate` passes, proving entities and migrations agree.
- 500 sensors seeded with the right interval split.

**Break**
- Insert the same reading **concurrently** from 10 threads — exactly one row, no
  `DataIntegrityViolationException` escaping to the caller.
- Same sensor, same timestamp, **different metric** → must be two rows, not a rejected duplicate.
- A reading with `recorded_at` in the year 2100 — does anything stop it at this layer? (Expected:
  no. That is M2's job. Record the gap rather than assume it is covered.)
- `NaN` / `Infinity` as a double — does Postgres accept it, and does it then poison `AVG`?

**Risk:** the concurrent-insert case is the one most likely to be wrong. `ON CONFLICT DO NOTHING`
handles it in Postgres; a naive select-then-insert would not. This is why we are not using H2.

---

## M2 — Ingestion API

**Goal:** R1 and R10. Sensors can post bundles; bad data is rejected with a useful message; good
data is idempotent.

**Build**
- `POST /api/v1/readings` — single bundle.
- `POST /api/v1/readings/batch` — bounded array, `207` partial-success semantics.
- Bean Validation on DTOs; per-metric range checks from `MetricType`.
- Clock-skew rule: reject `recorded_at` more than 5 minutes in the future.
- `@RestControllerAdvice` producing RFC 7807 problem responses.
- Micrometer counters: readings accepted, duplicates ignored, rejected (tagged by reason).

**Validate**
- Happy path, single and batch.
- Each validation rule has a test asserting status **and** message content.
- Posting the identical payload twice → `accepted:3, duplicatesIgnored:0` then
  `accepted:0, duplicatesIgnored:3`.
- A batch with one bad bundle among 50 → the other 49 persist, response names index and reason.

**Break**
- Empty `metrics` map; `null` metric value; unknown metric name `"TEMPRATURE"`.
- Unknown `sensorId` — 404, not a foreign-key 500.
- Out-of-range values: humidity 150, temperature −9999, pressure 0.
- `NaN`, `Infinity`, `1e308` as values.
- Malformed timestamp; timestamp with no timezone; `recorded_at` in 2100; `recorded_at` in 1970.
- Batch of 1,001 → 413 with the cap stated. Batch of 0 → 400, not a silent 201.
- A 50 MB request body — rejected by a size limit, not by an `OutOfMemoryError`.
- Malformed JSON, and a content-type of `text/plain`.
- Duplicate keys inside one bundle's metrics map.
- **Assert no response body leaks a stack trace, SQL, or a class name.**

**Risk:** the batch endpoint is where partial failure is easy to get wrong — specifically, letting
one invalid bundle roll back the whole transaction. ~~Transaction boundaries must be per-bundle
or the valid ones are lost.~~

**Resolved differently (DEC-018).** Per-bundle transactions turned out to be the wrong tool.
Validating the whole request first and writing only the survivors gives the same guarantee with
one batched statement and one sensor lookup: nothing invalid ever reaches SQL, so there is
nothing to roll back.

---

## M3 — Query API

**Goal:** R2–R6. The milestone the brief is really testing.

**Build**
- `GET /api/v1/readings/query` with the parameters in `01-architecture.md`.
- Date-range resolution: defaults, partial bounds, 1-to-31-day validation (A2/A3/A4).
- A single grouped native aggregate query — never N+1, never aggregation in Java.
- `sampleCount` and `unit` on every result.

**Validate**
- Known dataset with hand-calculated expectations for each of MIN/MAX/SUM/AVG.
- The brief's own example query returns the right numbers.
- All-sensors query (no `sensorIds`) and all-metrics query (no `metrics`).
- Omitted range → exactly a trailing 24 h.
- 12-hour range → 400. 60-day range → 400. Exactly 1 day and exactly 31 days → 200.
- A sensor with no data in range → absent from results, or present with `sampleCount: 0` —
  decide explicitly and test it. (Decision: **absent**, with the behaviour documented.)
- `from` older than the 35-day retention horizon → 400 naming the horizon, **not** an empty 200.
- `from` exactly at the horizon → 200. One second before it → 400. Test both sides of the edge.

**Break**
- `sensorIds=` empty string; a list of 500 IDs; an ID that does not exist; the same ID twice.
- `statistic=MEDIAN` → 400 naming the valid values, not a 500.
- `from` after `to`.
- `from`/`to` in different timezone offsets representing the same instant.
- A range spanning a DST boundary (Ireland changes clocks — assert UTC storage makes this a
  non-event, and prove it rather than assume it).
- SQL injection through `sensorIds` and `metrics` — confirm parameter binding, with a test that
  tries it.
- `SUM` over zero rows → must not be `null` in the JSON.
- Floating-point: assert `AVG` is rounded consistently and documented, not raw double noise.
- Unicode / 10,000-character sensor ID.
- A valid 31-day span placed entirely **outside** retention (e.g. six months ago) → must be a 400
  explaining the data is outside retention, never an empty result set. This is the silent-wrong-
  answer case and is the single most important assertion in this milestone.
- A span that **straddles** the horizon (starts 40 days ago, ends 10 days ago) → 400. We reject
  rather than silently truncating to the part we still hold, because a partial answer presented
  as a complete one is the same failure in a quieter form.
- Attempt to configure `retention.days` to contradict `max-span-days`. As built this is
  **unrepresentable**, not merely validated: `WeatherProperties` exposes no retention-days
  setter and derives it in `retentionDays()`, so the contradiction cannot be expressed in
  config at all. Stronger than a startup check — assert the derivation instead (done in M0).

**Risk:** the aggregate query is the one place a native query is justified, and therefore the one
place injection could be introduced. Binding must be verified by test, not by inspection.

**Outcome (M3 complete).** Built as planned, with four things worth recording:

- The anti-N+1 claim is now *measured*, not asserted in prose. A JDBC proxy counts statements and
  the test asserts a 500-sensor query costs the same as a one-sensor query (F-14). PostgreSQL's
  own scan counters cannot settle this — they cannot distinguish one statement probing an index
  500 times from 500 statements probing it once each, which are exactly the two cases in question.
- Filter lists are bound as arrays rather than assembled into `IN` clauses, so the SQL text does
  not vary with user input at all (DEC-026). Stronger than verifying a generated statement.
- The DST test **passed for the wrong reason** on the first attempt — October is outside
  retention from a December clock, so the service refused the range before any date arithmetic
  ran, and the test would have passed with timezone handling entirely broken (L-22, F-16).
- Two real defects were found by the Break step, both invisible to a status-code assertion: a
  `.formatted` precedence bug that printed the caller's own input as the system default (F-12),
  and a nanosecond-precision echoed window that made every default query unique (F-13).

---

## M4 — Observability and sensor health

**Goal:** the scenario we added — a sensor goes down and somebody needs to know.

**Build**
- `SensorHealthService` with the `1.5x` / `3x` multiplier rule.
- `@Scheduled` job; interval configurable, default 60 s.
- `GET /api/v1/sensors/health` with summary and per-sensor detail.
- Micrometer gauges `weather.sensors.down`, `weather.sensors.late`.
- Custom Actuator `HealthIndicator` (`sensorFleet`) — DOWN when any sensor is DOWN.
- WARN log naming offending sensor IDs, for a real alerting pipeline to match on.

**Validate**
- Time-controlled test (inject a fixed `Clock` — do **not** `Thread.sleep`): a 5-min sensor silent
  for 10 min is `LATE`, for 20 min is `DOWN`.
- A 24-h sensor silent for 30 h is `OK`, for 80 h is `DOWN` — the same rule, both intervals.
- Gauges reflect the counts; `/actuator/health` flips to DOWN and back.

**Break**
- A sensor that has **never** reported — `lastSeenAt` null must not NPE. What status? (Decision:
  `DOWN`, since a sensor that has never reported is exactly the failure we care about.)
- An inactive sensor — must be excluded, or a decommissioned station alerts forever.
- A backfill arriving for an old `recorded_at`: health must key off the **latest `recorded_at`**,
  and we must decide and document whether a backfill of stale data clears a DOWN status. (It
  should not, if `recorded_at` is still old — this is precisely why the model has two timestamps.)
- The health job throwing: does the scheduler die silently and stop all future checks?
- Health check over 500 sensors — one query, not 500. Assert the query count.

**Risk:** the scheduler swallowing an exception and never running again is a classic silent
failure. It must be tested, not assumed.

---

## M5 — Scale validation

**Goal:** demonstrate the design holds at the stated volume, with evidence rather than assertion.

**Build**
- A data generator (test-scope or a CLI profile) producing a **full retention window** of
  realistic traffic — 35 days, ~3.0M bundles, ~12M metric rows. This is steady state, not a
  waypoint: with retention in place the table never exceeds this size, so measuring here measures
  the permanent worst case.
- Capture `EXPLAIN (ANALYZE, BUFFERS)` for the main aggregate query.

**Validate**
- Single-sensor, 7-day, 2-metric query: p95 latency recorded, index-only scan confirmed.
- All-sensors, 30-day query: timing recorded. If it is slow, that is a **finding to document**,
  not a failure to hide — and the documented answer is a continuous aggregate / rollup table.
- Ingestion throughput well above the required ~1 bundle/sec.

**Break**
- Drop each index in turn and re-run `EXPLAIN` — proves the indexes are actually earning their
  keep rather than being cargo-cult.
- Query a range with no data at volume.
- Concurrent ingest while querying.

**Risk:** the all-sensors 30-day aggregate scans the most rows and is the likeliest weak point.
Finding and documenting that limit is a better interview outcome than not knowing it.

---

## M6 — Hardening, README, and final adversarial pass

**Build**
- README: what it is, how to run, API examples with `curl`, design decisions, **and an explicit
  "what is not done and why" section** — the brief asks for incomplete parts to be named.
- `documents/` reconciled against the code as actually built.
- OpenAPI via springdoc, if time allows.

**Validate**
- Clone into a clean directory, follow the README literally, with nothing cached. If any step is
  missing the README is wrong.
- Full `mvn verify` from clean.

**Break**
- A full adversarial pass across all endpoints at once, re-running every earlier Break case to
  catch regressions.
- Review every open issue: still true? still correctly scoped?

**Exit:** repository pushed under a **random name**, no reference to the hiring company anywhere
in the repo, PDF not committed.

---

## Scope boundaries

| Item | Status |
|---|---|
| Unbounded batch dumps (pagination/streaming) | Out — OI-01 |
| Admin update/delete of corrupted records | Out — OI-02 |
| Authentication / per-sensor credentials | Out — OI-03 |
| Rate limiting | Out — OI-04 |
| Retention *cleanup job* (the guards are in scope) | Out — OI-05 |
| Table partitioning | Out — OI-07 |
| Pre-computed rollups for long ranges | Out unless M5 shows it is needed — OI-06 |

Each is recorded in `04-open-issues.md` with the design we would have used, so "out of scope" is
visibly a decision rather than an omission.

## Milestone dependency order

`M0 → M1 → M2 → M3` is strictly sequential. `M4` needs M1 and M2 only. `M5` needs M3.
If time runs short, **M0–M3 is the complete, submittable answer to the brief**; M4–M6 are the
differentiators. Build in order so that an early stop still ships something coherent.
