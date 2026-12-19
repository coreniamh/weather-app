# 04 — Open Issues & Known Limitations

Two kinds of entry:
**Scoped out** — a conscious decision, with the design we would have used.
**Found** — something the Break step actually uncovered.

The brief asks that incomplete parts be named. This document is that answer, and the README
links to it.

---

## Scoped out

### OI-01 — Unbounded batch dumps
**Status:** Out of scope · **Severity:** Medium

A sensor offline for a week could hold ~2,000 bundles; the batch endpoint caps at 1,000, so the
client must split the dump. Over the cap returns `413` stating the limit — the failure is loud,
not silent.

**How we would do it.** Streaming ingest with Jackson's streaming parser so the payload is never
fully materialised, a server-assigned batch ID with a `202 Accepted` + status-polling endpoint,
and chunked commits so a failure mid-dump does not lose what already landed. For this demo the
cap plus a clear error is the honest trade.

---

### OI-02 — No admin correction or deletion of corrupted records
**Status:** Out of scope · **Severity:** Medium

A sensor with a drifting calibration writes plausible-but-wrong values, and there is no way to
fix or remove them. Readings are currently append-only.

**How we would do it.** `PATCH`/`DELETE /api/v1/admin/readings/{id}` behind authentication, as a
**soft delete** (`deleted_at`, `superseded_by`) rather than a hard one — aggregates would filter
on it, and the original value stays auditable. Plus an `audit_log` table recording who changed
what, when and why. Deliberately omitted: it needs the auth story (OI-03) to mean anything, and
an unauthenticated delete endpoint would be worse than none.

---

### OI-03 — No authentication or authorisation
**Status:** Out of scope · **Severity:** High for production, acceptable for a PoC

Anyone can post readings as any sensor. The brief does not ask for auth, but a third-party sensor
fleet makes this a real concern worth naming rather than ignoring.

**How we would do it.** Per-sensor API keys or mTLS, with the authenticated identity — not the
body's `sensorId` — determining which sensor a reading is attributed to. Otherwise one
compromised sensor can forge readings for the other 499.

---

### OI-04 — No rate limiting
**Status:** Out of scope · **Severity:** Medium

A malfunctioning sensor in a tight retry loop could saturate ingestion. Dedup limits the
*storage* damage but not the request load.

**How we would do it.** Per-sensor token bucket (Bucket4j), `429` with `Retry-After`.

---

### OI-05 — Retention *policy* is enforced, but the cleanup job is not implemented
**Status:** Partly out of scope · **Severity:** Medium

A 35-day retention window is defined and **enforced at both API boundaries** — queries reaching
past the horizon are rejected, and ingest of pre-horizon readings is rejected (DEC-012, DEC-013).
What is **not** implemented is the job that actually deletes the aged-out rows.

**Consequence of the gap.** Rows older than 35 days accumulate but are unreachable: no query can
return them, because the query guard rejects any window that reaches them. So this is a disk-
usage issue, not a correctness one — which is precisely why it was safe to defer. Left running
for a year the table would hold ~126M rows while only ~12M are reachable.

**How we would do it.** A nightly `@Scheduled` job issuing
`DELETE FROM reading WHERE recorded_at < now() - interval '35 days'` in bounded chunks
(`LIMIT 10000` in a loop) so a single long transaction never blocks ingestion or bloats WAL.
Chunking matters: one unbounded `DELETE` over months of accumulated rows would hold locks and
generate vacuum debt. Emit a Micrometer counter of rows reaped so the job's silence is
detectable.

**Production refinement we are not doing.** Archive to cold storage (Parquet on object storage)
before deleting. Thirty-five days is the right *hot* window for this API, but discarding weather
history outright is a real loss and a production system would not do it. The retention guard is
about what this service serves online, not about what the organisation should keep forever.

**Why deferring is defensible.** The expensive and error-prone half of retention is the pair of
guards that keep storage policy and API contract consistent, and those are built. The deletion
job is ~20 lines against an already-correct contract.

---

### OI-06 — No pre-computed rollups
**Status:** Conditional on M5 · **Severity:** Low (downgraded after DEC-012)

An all-sensors 31-day `AVG` aggregates ~12M rows. M5 measures whether that is acceptable.

**Downgraded because of retention.** Before DEC-012 this was an open-ended risk: the worst-case
query grew every year, so whatever M5 measured would have been obsolete within months. With a
35-day window the worst case is **constant** — ~12M rows, ~2.5 GB, largely in page cache — so a
single M5 measurement stays valid for the life of the service. Rollups become a latency
optimisation rather than a scalability necessity.

**How we would do it.** An hourly rollup table (`sensor, metric, hour, min, max, sum, count`)
maintained on ingest or by a scheduled job, with the query planner choosing rollups for long
ranges and raw rows for short ones. Note `AVG` must be derived from stored `sum`/`count` — an
average of averages is wrong unless the buckets are equally weighted, which they are not when a
sensor misses readings.

---

### OI-07 — No table partitioning
**Status:** Out of scope · **Severity:** Low (downgraded after DEC-012)

**How we would do it.** Monthly range partitioning on `recorded_at`, which turns retention
cleanup into a `DETACH PARTITION` (instant) rather than a chunked `DELETE` (minutes, plus vacuum
debt).

**Why it is no longer pressing.** Partitioning was originally motivated by unbounded growth. With
a bounded 35-day window the table holds ~12M rows in steady state, which a single unpartitioned
table with the covering indexes handles comfortably. Partitioning is now an optimisation of the
*cleanup job* (OI-05), not a scalability requirement — and since that job is itself deferred,
this follows it. Still worth noting that partitioning is far cheaper to adopt at table creation
than to retrofit.

---

### OI-08 — No runtime sensor registration
**Status:** Out of scope · **Severity:** Medium

The 500 sensors are seeded by a Flyway migration (DEC-015). Since ingestion refuses unknown IDs,
commissioning sensor 501 currently requires a schema migration and a redeploy — fine for a fixed
demo fleet, wrong for a real one.

**How we would do it.** `POST /api/v1/admin/sensors` behind the same authentication as OI-02,
taking `externalId`, `name`, `location` and `expectedIntervalSeconds`, plus `DELETE` as a
deactivation (`active = false`) rather than a hard delete, so historical readings keep their
foreign key and a decommissioned station stops alerting. Grouped with OI-02 because both are
admin surface that only makes sense once OI-03 exists.

---

## Found during Break steps

> Populated as milestones complete. Each entry: what we tried, what happened, what we did.

| ID | Milestone | What we tried | Result | Action |
|---|---|---|---|---|
| F-01 | M0 | Ran `mvn verify` with Docker running | **Failed.** Testcontainers could not find a Docker environment despite `docker info` succeeding. Cause: Colima serves its socket at `~/.colima/default/docker.sock`, and `/var/run/docker.sock` does not exist on this machine. Testcontainers does not read the active `docker context`. | Not a code defect — an environment one, but it would hit any reviewer not on Docker Desktop. Documented in the README with the two required env vars. Deliberately **not** hardcoded into the repo: a committed socket path would break Docker Desktop users, trading one broken setup for another. |
| F-02 | M0 | Started the app with an unreachable database (`DB_PORT=59999`) | **Passed, with a caveat.** Fails fast in 2.4 s and the root cause is named verbatim ("Connection to 127.0.0.1:59999 refused"). But there is no `APPLICATION FAILED TO START` block — Spring has no FailureAnalyzer for this — so the operator reads 111 lines of stack trace to find it. | Accepted. Compose already orders startup with `depends_on: service_healthy`, so the realistic path does not hit this. A custom `FailureAnalyzer` is not worth the weight in a PoC. Logged rather than fixed. |
| F-03 | M0 → **closed M1** | Corrupt a Flyway migration checksum and restart | **Closed.** Deferred from M0, which shipped no migrations. Now tested: `FlywayChecksumTamperTest` migrates a pristine container, tampers with the stored checksum of V1, and asserts `validate()` throws `FlywayValidateException` with "checksum mismatch". An edited migration cannot reach a deployed environment unnoticed. | Resolved. The test uses its own container, since it mutates `flyway_schema_history`. |
| F-04 | M1 → **closed M2** | Insert a reading dated the year 2100 | **Closed at the ingestion layer.** The repository still stores it — persistence deliberately holds no opinion about the clock — but `POST /api/v1/readings` now rejects it as `TIMESTAMP_IN_FUTURE`, with a 5-minute skew tolerance for sensor clock drift. A reading 4 minutes ahead is accepted; 10 minutes ahead is not. | Resolved. The M1 characterisation test still pins the persistence-layer behaviour, so the two layers' responsibilities stay explicit rather than merging by accident. |
| F-05 | M1 | Insert three readings separated by 400 ns and 600 ns | **Real defect, low impact.** Three distinct `Instant`s became **two** rows. `TIMESTAMPTZ` holds microseconds and *rounds* rather than truncates, so base and base+400 ns collapse to one stored instant while base+600 ns rounds up to another. Because the stored timestamp is the dedup key, two readings the application considered distinct were silently merged. | Accepted for this domain and documented. Weather stations report at second or minute granularity, many orders of magnitude coarser. Not silently ignored, because it is a *silent merge of distinct data*: anyone reusing this schema for high-frequency data must know the dedup key resolves to one microsecond. Tests pin both the limit and the resolution that does survive. |
| F-06 | M1 | Round-trip an instant with the JVM default timezone set to UTC+14, and dedup the same instant across two different JVM zones | **Passed.** The absolute instant survives unchanged and the cross-zone duplicate is still recognised as a duplicate. | No action. DEC-010 asserted UTC correctness; this converts that assertion into evidence. Worth keeping, since a regression here would corrupt the dedup key globally and silently. |

| F-07 | M2 | First run of the ingestion tests after wiring strict JSON duplicate-key detection | **Failed — all 25 tests errored.** Not a test problem: the Spring context would not start. `Jackson2ObjectMapperBuilder.featuresToEnable` rejected `StreamReadFeature.STRICT_DUPLICATE_DETECTION` with "Unknown feature class". Spring's builder maps only the older `JsonParser.Feature` family, not Jackson's newer `StreamReadFeature`. | Fixed by using `JsonParser.Feature.STRICT_DUPLICATE_DETECTION`, which is the same switch under the older name. Worth recording because the failure surfaced as 25 identical errors with the real cause suppressed by JUnit's context-failure threshold — the first reported message named a router bean, five frames away from the actual mistake. |
| F-08 | M2 | Send a request body with `Transfer-Encoding: chunked` and no `Content-Length` | **Was an open gap; now CLOSED in M2a.** `RequestSizeLimitFilter` read `Content-Length` only, and a chunked request declares none, so the guard could not fire. | **Fixed (DEC-022).** The body is now wrapped in a counting stream that fails on the read crossing the limit, whatever the framing. Verified over a real socket, chunked, at 5 MiB and 50 MiB. |
| F-09 | M2 | Post a 5 MiB body over real HTTP against the running container | **Passed.** Refused with 413 naming both the actual and the maximum size, by the filter, before Jackson allocated anything. The application stayed healthy afterwards. | No action. Verified through real HTTP rather than MockMvc, because the filter chain is precisely what MockMvc can be configured to skip. |
| F-10 | M2a | Send a 5 MiB chunked body, then an identical 5 MiB body with a declared length, and compare the two responses | **Passed.** Both are 413, and the `detail` differs: the declared one states the exact size, the chunked one states that no size was observed. | No action. The pair is the actual regression test for F-08 — asserting only the status code would still pass with the counting layer deleted, because the `Content-Length` layer would cover it. |
| F-11 | M2a | Send a 50 MiB chunked body, twelve times the cap, and measure how much of it was transmitted | **Passed.** 413 returned in 0.25 s after ~17 MiB of the 50 MiB left the client; the remaining ~33 MiB was never sent, and the service stayed healthy and still ingesting. Tomcat closes the connection, having delivered the response first. | No action. Confirms the guard is a byte *cap*, not a byte *check*: the bytes genuinely do not arrive. The ~17 MiB overshoot is socket buffering and Tomcat's `maxSwallowSize`, not application heap — the parser saw 4 MiB. |
| F-12 | M3 | Assert the error text for an unknown `statistic` | **Found a real bug.** The message came back as *"Valid values are %s. The default is MEDIAN."* — `.formatted(...)` had bound to the last literal of a concatenated string instead of the whole message, so two placeholders were never filled and the caller's own input was printed as the default. | **Fixed** by parenthesising the concatenation. Found only because the test asserted the *content* of the message rather than the status code. A 400 was returned either way. |
| F-13 | M3 | Read the `from`/`to` a default query echoes back | **Found a real defect.** The window was echoed to nanosecond precision (`2026-12-17T19:57:55.365914052Z`), so no two default queries ever agreed on the window they answered — uncacheable, uncomparable, and noise in any chart label. | **Fixed.** The clock reading is truncated to the second before anything is derived from it. Cost: the newest fraction of a second is excluded, which is below the resolution of any sensor here. |
| F-14 | M3 | Count JDBC statements for a 1-sensor query and a 500-sensor query | **Passed.** Both issue the same number of statements: one batched existence check plus one aggregate. Omitting `sensorIds` costs one, there being nothing to check. | No action. Asserted as *equality between the two*, not as an absolute bound — a bound would need revising whenever a framework added a round trip and would quietly stop meaning anything. |
| F-15 | M3 | Send SQL injection through `sensorIds`, `metrics` and `statistic` | **Passed.** The `sensorIds` payload is bound as an array element and comes back as an unknown sensor id; `metrics` and `statistic` are rejected at the enum parse, before SQL. The `reading` table is asserted intact afterwards. | No action. The one interpolated token in the SQL is the aggregate function name, taken from an enum constant, so only four strings can ever reach it. |
| F-16 | M3 | Query a range spanning Ireland's October clock change | **Passed, and the test had to be rewritten to be meaningful.** The first version asserted a 400 — correct, but only because a December clock cannot reach October within retention, which says nothing about DST. The instant arithmetic is now pinned directly in SQL instead. | No action, but noted: a test can pass for a reason unrelated to what it claims to check. |
| F-17 | M3a | Submit one bundle naming a metric under two spellings: `{"TEMPERATURE":8.4,"temperature":22.1}` | **Found silent data loss.** `201 {"accepted":1,"duplicatesIgnored":1,"rejectedCount":0}` with 22.1 gone. Strict JSON duplicate detection compares raw keys; metric parsing is case-insensitive, so the collision happened after the guard and `ON CONFLICT DO NOTHING` absorbed a real reading as if it were a replay — inflating the counter an operator reads as "sensors retrying". | **Fixed (DEC-029).** Keys are grouped by parsed metric and every key of a metric named more than once is rejected. Found by **external review**, not by this project's own Break steps, which had tested the raw-duplicate case and treated the question as closed. |
| F-18 | M3a | Submit one bundle carrying 20,000 unknown metric keys | **Found 7× response amplification.** A 0.5 MB request returned a 3.8 MB response; the reviewer measured 16× with longer keys, which at the 4 MiB body cap is tens of MB of rejection objects held whole in heap. The 1000-bundle cap and the 4 MiB byte cap each bound a different dimension, and per-bundle metric count was the gap between them. | **Fixed.** `max-metrics-per-bundle` (20) rejects the bundle, `max-reported-rejections` (100) truncates the echoed list while `rejectedCount` stays truthful, and an echoed metric key is capped at 64 characters. |
| F-19 | M3a | `GET /actuator/health` unauthenticated | **Found an information leak.** `show-details: always` with no security starter returned the absolute deployment path, free disk capacity and the database product to any caller. Reviewing the fix showed the hole was larger than reported: `/actuator/prometheus` was equally public and carries far more operational detail. | **Fixed twice.** First `show-details: when-authorized`, which was wrong once the user confirmed authentication stays out of scope — nothing can ever be authorised, so it hid the details permanently and bought safety by destroying the diagnostics. Replaced by a separate management port (DEC-032): production does not publish 9090, so every endpoint is unreachable from outside while staying fully available inside the network, and the details come back. |
| F-20 | M3a | Parse a lowercase metric name under a Turkish default locale | **Found a latent defect.** `toUpperCase()` with no locale folds `i` to a dotted `İ`, so `humidity` becomes `HUMİDİTY` and every lowercase metric a real sensor sends would be rejected — on a correctly configured JVM in the wrong region. | **Fixed:** `Locale.ROOT` in `MetricType.parse` and `Statistic.parse`, pinned by a test that sets the default locale to `tr-TR`. |
| F-21 | M3a | Bind a blank `clock-skew-tolerance` in YAML | **Found a startup check missing.** It was the only property in `Ingest` without a constraint; a blank value binds to null and fails inside the ingest transaction as a 500 — a configuration mistake surfacing as a runtime fault on the hot path. | **Fixed:** `@NotNull`, so it fails at startup like every sibling. |
| F-22 | M3a | Consider the mutating tests under parallel execution | **Open, by choice.** `nanWouldPoisonAggregates` drops and restores a CHECK constraint on the shared container, and `TimestampFidelityTest` mutates the JVM default timezone. Both are correct serially, which is how surefire is configured, and both would corrupt a parallel run. | Documented in both files rather than fixed. A JVM or container per class costs more than the risk is worth at this size; the note is what makes it a decision instead of an accident. |
| F-23 | M3a | Cover `SizeLimitedRequestWrapper.getReader()` | **Found an untested path.** Its own javadoc argued the reader is the path a future handler will take, and that was the one path with no test. | **Fixed:** tests for the reader hitting the cap and for an unparseable client charset falling back to UTF-8 rather than becoming a 500. |
| F-24 | M3a | Assert `/actuator/prometheus` is absent from the API port | **Caught a test that would have passed for the wrong reason.** Spring Boot disables metrics export in tests, so the scrape endpoint 404s on *every* port and the assertion proved nothing about port separation. | **Fixed** with `@AutoConfigureObservability`, and the test now ingests a reading before scraping — closing a gap nothing covered: `IngestionMetricsTest` reads the `MeterRegistry` directly, which says nothing about whether an operator can actually see the counters. Same trap as L-22, caught before commit this time. |
| F-25 | M3b | Submit two bundles in one batch naming the same sensor, metric and instant with different values | **Found the same silent data loss one layer out.** `201 {"accepted":1,"duplicatesIgnored":1}` with 22.1 destroyed. DEC-029 had closed this *within* a bundle; across bundles both rows reached the upsert and `ON CONFLICT DO NOTHING` absorbed one. The existing batch-duplicate test posts three *identical* bundles, so it could not see it. | **Fixed (CONTRADICTORY_VALUE).** Rows are grouped by the columns the unique index covers and any disagreeing group is rejected whole. Identical values across bundles deliberately remain an ordinary duplicate — resending is how a backfill resumes. Found by **external review**; the first fix for F-17 had been treated as complete. |
| F-26 | M3b | Paste the README's own commands with the clock moved forward | **Found the documentation expires.** Every example hardcoded December 2026 timestamps; a POST pasted six weeks later returns `OUTSIDE_RETENTION_WINDOW` and the query example returns "spans 38 day(s)". | **Fixed.** Commands generate timestamps with `date`; the remaining literals are in an illustrative response body, now labelled as such. `scripts/demo.sh` does the same, so it works whenever it is run. |
| F-27 | M3b | Start a clean stack and run the brief's headline query | **Found the obvious gap.** It returns `{"results":[]}`, because nothing seeds data. The one thing a reviewer wants to see required hand-crafting POSTs first. | **Fixed:** `scripts/demo.sh` seeds a day of readings and runs the brief's example, idempotent replay, the retention refusal and the unknown-sensor 404. Wired into CI so it cannot rot. |
| F-28 | M3b | Look for CI | **Absent.** Conspicuously so, given the amount of process documentation here, and the suite's Colima workaround meant nothing proved it green on a default-configured machine. | **Fixed:** `.github/workflows/ci.yml` runs `mvnw verify` with no socket override, then builds the image and runs the demo end to end. |
| F-29 | M3b | Check whether the Hibernate tuning properties do anything | **Found three inert settings.** `batch_size`, `order_inserts` and `jdbc.time_zone` were configured on a path nothing writes through — ingestion is JdbcTemplate, aggregates are native SQL. | **Fixed:** removed, along with the unused `ReadingRepository`, and DEC-033 states where the JPA boundary actually falls. |
| F-30 | M4 | Backfill a week-old reading for a DOWN sensor and re-check health | **Passed.** Still DOWN. Health keys off `recorded_at`, so a cache dump arriving today proves the sensor is talking again without claiming it is up to date — which is exactly why the model carries two timestamps (DEC-007). |
| F-31 | M4 | Move a LATE sensor back on schedule and re-read the gauge without restarting | **Passed.** The gauge reports 0. Bound as a function rather than a cached value, so a scrape re-evaluates it; a cached gauge would still say 1. This is the assertion that makes DEC-035's "no scheduler" claim real rather than stated. |
| F-32 | M4 | Check health with 500 sensors and count statements | **Passed.** One `LEFT JOIN` aggregate. A `LEFT JOIN` specifically, because an inner one would drop sensors that have never reported — the ones most worth knowing about. |

---

## Risks being carried

| Risk | Milestone | Mitigation |
|---|---|---|
| Concurrent duplicate insert raises an exception instead of being absorbed | M1 | `ON CONFLICT DO NOTHING`; explicit 10-thread concurrency test |
| One bad bundle rolls back a whole valid batch | M2 | ~~Per-bundle transaction boundary~~ → **superseded by DEC-018**: the request is validated first and only survivors are written, so an invalid bundle never reaches the database and there is nothing to roll back |
| Native aggregate query vulnerable to injection | M3 | **Closed (F-15).** Filter lists bound as `text[]`, so the SQL text never varies with user input (DEC-026); the only interpolated token comes from an enum. Injection attempted through all three parameters as a test |
| Scheduled health job dies silently on an exception | M4 | Exception handling inside the job; test that a throwing check does not stop later runs |
| All-sensors 31-day query too slow at volume | M5 | Measured, not assumed; retention caps the worst case at a constant ~12M rows, and OI-06 is the prepared answer |
| Query past the retention horizon returns an empty result instead of an error — a wrong answer that looks valid | M3 | Query guard rejects with 400 (DEC-012); tested on both sides of the edge and for spans straddling it |
| `max-span-days` and `retention.days` drift apart in config, silently shrinking the queryable window | M0 / M3 | Retention derived from max span, not set independently; contradictory values fail at startup |
| Backfilled stale data wrongly clears a DOWN status | M4 | Health keys off `recorded_at`, not `received_at` (DEC-007); explicit test |
