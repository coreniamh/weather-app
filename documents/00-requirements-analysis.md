# 00 — Requirements Analysis

Source: `Coding Challenge Backend 2025 (4).pdf`. This document separates what the brief
actually mandates from what we inferred, so that in the interview every line of code can be
traced to either a requirement or a stated assumption.

## 1. Mandated requirements (direct from the brief)

| # | Requirement | Source wording |
|---|---|---|
| R1 | Receive new metric values via an API call | "receive new metric values as the weather changes around the sensor via an API call" |
| R2 | Query by one, many, or **all** sensors | "One or more (or all sensors) to include in results" |
| R3 | Query by one or more metrics | "The metrics (e.g. temperature and humidity)" |
| R4 | Statistic selectable: min, max, sum, average | "The statistic for the metric: min, max, sum or average" |
| R5 | Date range between one day and one month | "A date range (between one day and a month...)" |
| R6 | Default when range unspecified | "...if not specified, the latest data should be queried" |
| R7 | REST API, no UI | "This application should be a REST API (no UI needed)" |
| R8 | Java preferred | "preferably be Java, JavaScript/TypeScript or Python" |
| R9 | Data must be persisted | "persisted in some kind of database/storage" |
| R10 | Input validation and exception handling | "Include input validation and exception handling" |
| R11 | Unit/integration tests (not full coverage) | "We don't expect complete test coverage" |
| R12 | README with run instructions | "Include instructions on how to run" |
| R13 | Public repo, random name, no reference to the hiring company | "make the repository name a random string" |

## 2. Ambiguities in the brief, and how we resolved them

### A1 — "average value" vs "min, max, sum or average"

The brief says the application "should return the average value for these metrics" and then,
on the next line, that the query defines "the statistic for the metric: min, max, sum or average".
These contradict each other.

**Resolution:** `statistic` is a request parameter accepting `MIN | MAX | SUM | AVG`, defaulting
to `AVG` when omitted. This satisfies both readings — the example query ("give me the average
temperature and humidity") works with no `statistic` supplied.

### A2 — What does "the latest data" mean?

Three defensible readings: (a) the single newest reading per sensor/metric, (b) a trailing
24-hour window, (c) the most recent complete calendar day.

**Resolution:** trailing 24 hours, i.e. `to = now()`, `from = now() - 24h`.

**Rationale:** R5 sets the *minimum* valid range at one day, so one day is the natural floor for
the default. It also keeps the response shape identical whether or not a range was supplied —
reading (a) would make `MIN`/`MAX`/`SUM` meaningless over a single value and would force a
second response schema.

**Accepted trade-off:** one of the 200 daily-reporting sensors may contribute only a single
reading to a 24h window, so its `AVG` equals that reading. This is correct but can look odd in a
UI. We mitigate it by returning `sampleCount` on every result so a consumer can see the
aggregate's weight. Recorded as a known limitation, not a bug.

### A3 — Partial date range

The brief does not say what happens when only one bound is supplied.

**Resolution:** `from` only → `to = now()`. `to` only → `from = to - 24h`. The resulting span is
then validated against the 1-day/31-day rule like any explicit range.

### A4 — "between one day and a month"

**Resolution:** a span of `>= 1 day` and `<= 31 days`, validated inclusively. We use 31 days
rather than a calendar month so the rule is deterministic and does not depend on which month the
query lands in. A request for 12 hours or 60 days is rejected with HTTP 400 and a message naming
the actual span.

**Note — span is not recency.** This rule bounds how *long* a window may be, not how far back it
may start. A query for 1–31 March is a valid 31-day span even if today is December. That
distinction is what forces the retention window to be enforced on queries as well as storage —
see A6 and DEC-012.

### A6 — How far back can data be queried?

The brief is silent on retention. Left unbounded, `reading` grows forever (~126M rows/year) for
data that may never be queried.

**Resolution:** retain **35 days** and reject queries that reach further back, with HTTP 400.

**Rationale.** The maximum queryable span is 31 days (A4). Data older than the retention horizon
can therefore never appear in a result that we are able to serve completely, so retaining it buys
nothing. 35 rather than 31 gives four days of slack for the cleanup job's own cadence, for
late-arriving backfill, and for timezone edges.

**Why the query guard is not optional.** If we aged data out at 35 days but still *accepted* a
query for six months ago, we would return an empty result indistinguishable from "that sensor
reported nothing in that period" — a silently wrong answer. Storage policy and API contract have
to be derived from the same number or they drift apart into a correctness bug.

### A5 — Is a "metric value" one number or a bundle?

The brief implies a single metric value per call. The operational context (below) says sensors are
all-in-one weather stations sending several metrics at once.

**Resolution:** the ingestion payload is a **bundle** — one sensor, one timestamp, and a map of
one or more metrics. A bundle containing a single metric satisfies the literal brief; the map
satisfies reality without a second endpoint.

## 3. Operational context (supplied by us, not in the brief)

These came from our own analysis of how the service would really be deployed. They are documented
as assumptions so that the interviewer can see they were deliberate.

- **500 third-party sensors.** 300 report every 5 minutes; 200 report every 24 hours.
- **Volume:** `300 x 288 + 200 = 86,600` bundles/day. At ~4 metrics per bundle that is
  ~346k metric rows/day, ~126M rows/year *if retained indefinitely*. With the 35-day retention
  window (DEC-012) the table reaches a **steady state of ~12M rows (~2.5 GB with indexes)** and
  stops growing. Well inside what a single Postgres instance handles, which is why we are not
  reaching for a time-series database — see `03-decision-log.md` DEC-003.
- **Write rate:** ~1 bundle/sec average. Peak is bursty, not sustained. This is a read-heavy
  system, not a write-constrained one.
- **Duplicates are expected.** Sensors retry. Every payload is timestamped and ingestion is
  idempotent on `(sensor, metric, recorded_at)`.
- **A UI will eventually consume this.** No UI is built, but the query API is shaped for one:
  `sampleCount` on aggregates, a sensor-health endpoint, and consistent response envelopes.

## 4. Scenarios we chose to handle

| Scenario | Decision |
|---|---|
| Sensor goes down and stops reporting | **In scope.** Staleness detection against each sensor's expected interval, exposed as metrics, an Actuator health indicator, and a queryable endpoint. See `02-implementation-plan.md` M4. |
| Sensor goes offline, caches readings, dumps them in one JSON | **Partly in scope.** A batch endpoint accepts a bounded array of bundles so backfill works. Unbounded dumps are rejected with a clear error rather than silently truncated. |
| Pagination / streaming of very large dumps | **Out of scope**, deliberately. Documented in `04-open-issues.md` with the design we would use. |
| Corrupted data needing admin correction or deletion | **Out of scope**, deliberately. Documented with the intended design (soft-delete + audit trail) in `04-open-issues.md`. |
| Authentication / multi-tenancy | **Out of scope.** Noted — a real third-party sensor fleet needs per-sensor credentials. |

## 5. Submission-hygiene note

R13 requires a randomly named public repository with no reference to the hiring company. Two
consequences for this project:

1. The local directory is currently `weather-app`. The **remote** repository must be given a
   random name before publishing.
2. `Coding Challenge Backend 2025 (4).pdf` names the hiring company and is their material. It must
   be added to `.gitignore` and must not be committed to a public repository.
