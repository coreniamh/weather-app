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

## M5 — Scale validation `scripts/scale-test.sh`

A full retention window loaded straight in SQL: 12,124,000 rows in 423 s, generated at each
sensor's own cadence so the 300/200 split produces the real mix. 976 MB of heap under 2,331 MB of
indexes — the indexes are 2.4x the table, which is the price of three B-trees on a narrow row.

Measured after `VACUUM ANALYZE`, because the first pass skipped it and every "index only" scan was
still visiting the heap for every row. That described a table no running service has.

| query | p50 | p95 |
|---|---|---|
| one sensor, 7 days, 2 metrics (the brief's query) | 1.7 ms | 2.4 ms |
| every sensor, every metric, 30 days | 4,872 ms | 5,435 ms |
| a one-day range with no readings in it | 0.1 ms | 0.3 ms |
| sensor health, lateral (as built) | 2.7 ms | 3.6 ms |
| sensor health, grouped max (as it was) | 6,750 ms | 11,669 ms |

**The widest legal query takes five seconds, and that is the limit of this design.** Everything
scoped by sensor answers from the index alone with `Heap Fetches: 0`; the all-sensors 30-day
aggregate touches 3.4M rows per worker and cannot be helped by another index. A rollup table keyed
on `(sensor, metric, day)` is the answer and is not built. Finding the limit was the point of this
milestone — a number beats an assurance.

**M4's rewrite is worth about 2,500x**, which until now was an argument from how indexes work.
Dropping each index in turn, inside transactions that are rolled back so the database is never
left worse off:

| index dropped | query | with | without |
|---|---|---|---|
| `idx_reading_sensor_time` | sensor health | 2.7 ms | 14,768 ms |
| `idx_reading_metric_time` | 30 days, all sensors | 4,872 ms | 8,104 ms |
| `uq_reading_dedup` | one sensor, 7 days | 1.7 ms | 8.3 ms |

Every index earns its keep, and none is cargo cult. Dropping the dedup index does not break the
narrow query outright, because the health index partly covers it — at five times the cost and with
a heap fetch per row.

Ingest against the loaded table: 2,000 rows in 0.89 s, or 2,245 rows/sec where the fleet produces
4. Four of those rows collided with generated readings and came back as `duplicatesIgnored`, which
is idempotency working against real data rather than a fixture.

**It also found a bug the suite could not.** At 12M rows the planner starts choosing parallel
plans, and parallel workers put their state in `/dev/shm`, which Docker caps at 64 MB by default.
Both `VACUUM` and the widest query failed with `could not resize shared memory segment ... No space
left on device`. `docker-compose.yml` now sets `shm_size: 1gb`. No test could have caught this: the
suite's tables are far too small for any plan to go parallel.

One further confirmation. The `cardinality(?) = 0` guards in the aggregate SQL cost nothing
measurable — 1.7 ms against 1.6 ms without them — so the decision to leave the unreachable metrics
guard in place rests on a number rather than on reading the SQL.

## M6 — Hardening and the final adversarial pass `scripts/adversarial.sh`

**The README was followed literally from a clean clone**, not from this working copy: cloned from
the remote into an empty directory, `docker compose up --build`, `./scripts/demo.sh`, then
`./mvnw verify`. All of it worked first time, and the clone's suite is the same 154 tests green.
The clone also confirms what a reviewer receives: 81 files, no PDF, and no reference to the hiring
company anywhere in the tree, in any file's contents, or in any historical path or commit message.

**Every break-test case from every milestone, re-run at once over real HTTP** — 46 of them, all
passing. This is a different question from the suite, which runs through MockMvc and therefore
never crosses a socket: it cannot see the body-counting filter, the container's own request
limits, or whether actuator really is absent from port 8080. CI now runs it against the built
image on every push, and it exits non-zero on the first unmet expectation.

Writing it found four problems, three of them in the tests rather than the service — which is the
same lesson as M3's DST case, in a new place:

- A 5 MiB chunked body of repeated `x` returned 400, not 413. The payload was not valid JSON, so
  the parser rejected it on its first token and never read far enough to trip the byte counter.
  The test now sends 5 MiB of *valid* bundles. An invalid payload would have passed this test for
  the wrong reason.
- The 100,000-key flood died with "Argument list too long" — 2.7 MB does not fit in `argv`. It
  goes through a file now, and the service answers in 245 bytes.
- The sub-second echo case computed its two bounds from two different clock readings, so real
  time drifted between them and the span landed under a day — failing on the very rule it was
  written to test around.
- The real one: a 10,000-character sensor id is refused by Tomcat before the dispatcher runs, so
  the response is the container's HTML rather than problem+json. Not fixable from inside the
  application, and raising the header limit only moves the boundary while accepting larger abuse.
  The test asserts what actually matters — that the refusal names no server, version or stack —
  and DESIGN.md records it as the second exception to the RFC 7807 contract.

## Not done

Scope decisions are listed in [DESIGN.md](DESIGN.md). The one piece of planned work left
undone is **pre-computed rollups**, which M5 turned from a precaution into a measured need.

## Where this process failed

One bug got past it. Contradictory readings were rejected *within* a bundle but not *across*
bundles in the same request, so two bundles disagreeing about one reading still reached the
upsert and one real value was destroyed — the identical failure M3a had just fixed, one layer
out. The Break step for M2 and M3a both missed it; an external review found it, and `5c1dba8`
fixed it. The habit worth keeping from that is to re-ask a fixed question at every layer it
could apply to, not only the one where it was found.

The same shape appeared twice more after that. A fix for one date-range edge introduced a bug at
the other, dropping a reading at `.500` from a window a caller had ended at `.600` — found by
review, not by the Break step that had just signed off the fix. And the first scale measurement
skipped `VACUUM ANALYZE`, so every "index only" scan was still visiting the heap and the figures
described a table no running service has; caught only because a plan claiming to be index-only
reported `Heap Fetches: 4030`. Both say the same thing: the moment after a fix is when the next
bug is least likely to be looked for.
