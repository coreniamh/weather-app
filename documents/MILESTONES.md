# Milestones

What each milestone delivered, how it was validated, and what attacking it found. The full
forward-looking plan, written before any code, is in git history
(`git show 405a703:documents/02-implementation-plan.md`).

## Working method

Five steps per milestone: **read** the requirement and the code that exists, **plan** what "done"
means, **build**, **break** — deliberately attack what was just written — then **reflect** and
commit code and documentation together. The Break step is the one normally skipped, and it is
where most of what follows came from. A milestone was not done because the code ran; it was done
once the Break step had been attempted and its results written down.

## M0 — Scaffold `2f3b082`

Maven, Spring Boot 3.5, Java 21 release target, Postgres 16 under Compose, Flyway with
`ddl-auto=validate`, Actuator.

Validated by `mvn clean verify` on an empty suite and a health check against the container.
Breaking it: starting the app with Postgres stopped fails with a readable message, and a tampered
migration checksum fails startup rather than drifting — now asserted by `FlywayChecksumTamperTest`.

## M1 — Domain model and schema `25cad28`

Narrow `reading` table, `sensor` register seeded with 500 stations at the two reporting intervals,
and the unique index that makes ingestion idempotent.

Validated against real PostgreSQL under Testcontainers, never H2 — `ON CONFLICT DO NOTHING` is the
behaviour under test. Breaking it: ten threads racing to insert the same reading produce exactly
one row with no exception reaching a caller; the same sensor and instant under a *different*
metric correctly produces two rows. A reading dated 2100 was **not** stopped at this layer, as
expected — recorded as a gap rather than assumed covered, and closed in M2.

## M2 — Ingestion API `5408115`, `d23b4d8`

Single and batch endpoints, per-metric range validation, clock-skew rule, RFC 7807 errors,
Micrometer counters. 207 for partial success.

The plan called for a transaction per bundle so one bad bundle could not roll back the rest.
Validating the whole request first and writing only the survivors gives the same guarantee with
one batched statement and one sensor lookup — nothing invalid reaches SQL, so there is nothing to
roll back.

Breaking it found a real gap: the 4 MiB body cap only applied to requests that *declared* a
`Content-Length`, so a chunked 50 MiB upload bypassed it entirely. Closed in `d23b4d8` by counting
bytes as they arrive and cutting the stream off mid-upload; `RequestBodySizeLimitTest` now proves
it over a real socket.

## M3 — Query API `590d61b`, `63da240`, `e469f3c`

One grouped native aggregate, date-range resolution, the retention horizon, `sampleCount` and
`unit` on every row.

The anti-N+1 claim is measured rather than asserted: a JDBC proxy counts statements and
`QueryStatementCountTest` shows a 500-sensor query costs what a one-sensor query costs.

Breaking it found two defects invisible to a status-code assertion — a `.formatted` precedence bug
that reported the caller's own input as the system default, and a nanosecond-precision echoed
window that made every default query unique and therefore uncacheable. A third lesson was worse:
the DST test **passed for the wrong reason**, because an October date is outside retention from a
December clock, so the service refused the range before any timezone arithmetic ran. It would have
passed with timezone handling completely broken.

Two later fixes belong to this milestone. `63da240` closed silent data loss on case-variant metric
keys, where `{"TEMPERATURE":8.4,"temperature":22.1}` passed Jackson's duplicate detection and then
collapsed in the upsert, destroying a real reading and reporting it as a replay. `e469f3c` moved
Actuator to its own port after the health endpoint turned out to be exposed beside the public API.

## M4 — Sensor health `bf2d25d`

The scenario added to the brief: a sensor goes down and somebody needs to know. OK/LATE/DOWN at
1.5x and 3x each sensor's own interval, one grouped query, always 200.

Built deliberately **without** the planned `@Scheduled` job and custom `HealthIndicator`. A
Prometheus scrape is already a heartbeat every 15–60 seconds, so binding the gauges to a function
re-checks the fleet on that cadence with no thread, no cached state and nothing between the
database and the alert that can stop running unnoticed — which was the risk the plan named for the
scheduler. Time-controlled via an injected `Clock`; no `Thread.sleep` anywhere.

Breaking it: a sensor that has never reported is DOWN rather than OK and does not NPE; inactive
sensors are excluded so a decommissioned station cannot alert forever; health keys off the latest
`recorded_at`, so a backfill of stale data does not clear a DOWN status.

## Not done

**M5 (scale validation)** — a generator for a full 35-day retention window (~12M rows) and
`EXPLAIN (ANALYZE, BUFFERS)` against it. Query plans have not been measured at volume, so the
all-sensors 30-day aggregate remains the untested weak point.

**M6 (final adversarial pass)** — a clean-clone run of the README and a re-run of every earlier
Break case to catch regressions across all endpoints at once.

## Where this process failed

One bug got past it. Contradictory readings were rejected *within* a bundle but not *across*
bundles in the same request, so two bundles disagreeing about one reading still reached the
upsert and one real value was destroyed — the identical failure M3a had just fixed, one layer
out. The Break step for M2 and M3a both missed it; an external review found it, and `5c1dba8`
fixed it. The habit worth keeping from that is to re-ask a fixed question at every layer it
could apply to, not only the one where it was found.
