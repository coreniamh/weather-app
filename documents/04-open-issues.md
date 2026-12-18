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

---

## Risks being carried

| Risk | Milestone | Mitigation |
|---|---|---|
| Concurrent duplicate insert raises an exception instead of being absorbed | M1 | `ON CONFLICT DO NOTHING`; explicit 10-thread concurrency test |
| One bad bundle rolls back a whole valid batch | M2 | Per-bundle transaction boundary; test asserting 49 of 50 persist |
| Native aggregate query vulnerable to injection | M3 | Parameter binding; an injection attempt as a test case |
| Scheduled health job dies silently on an exception | M4 | Exception handling inside the job; test that a throwing check does not stop later runs |
| All-sensors 31-day query too slow at volume | M5 | Measured, not assumed; retention caps the worst case at a constant ~12M rows, and OI-06 is the prepared answer |
| Query past the retention horizon returns an empty result instead of an error — a wrong answer that looks valid | M3 | Query guard rejects with 400 (DEC-012); tested on both sides of the edge and for spans straddling it |
| `max-span-days` and `retention.days` drift apart in config, silently shrinking the queryable window | M0 / M3 | Retention derived from max span, not set independently; contradictory values fail at startup |
| Backfilled stale data wrongly clears a DOWN status | M4 | Health keys off `recorded_at`, not `received_at` (DEC-007); explicit test |
