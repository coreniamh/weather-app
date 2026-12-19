# 03 — Decision Log

ADR-style. One entry per decision that a reviewer could reasonably have made differently.
Appended to at the Reflect step of every milestone.

---

### DEC-001 — Java 21 + Spring Boot 3 + PostgreSQL
**Milestone:** M0 · **Status:** Accepted

**Context.** Brief prefers Java and requires persistence; no other constraints.

**Decision.** Java 21 (LTS, `maven.compiler.release=21` even though local JDK is 22), Spring Boot 3,
PostgreSQL 16.

**Alternatives.** Quarkus or Micronaut — faster startup, but Spring is the lingua franca for a
reviewer reading unfamiliar code in fifteen minutes, and legibility matters more here than boot
time. Plain JDBC — fewer layers, but hands back validation and transaction management for no gain.

**Consequence.** Needs Docker to run. Mitigated by Compose and a documented one-command start.

---

### DEC-002 — Narrow reading table, not a wide bundle table
**Milestone:** M1 · **Status:** Accepted

**Context.** Sensors are all-in-one stations sending 1–5 metrics per bundle. Two models were
available: one row per bundle with a nullable column per metric (wide), or one row per
sensor/metric/timestamp (narrow).

**Decision.** Narrow.

**Why.**
- Queries select *specific* metrics (R3). The narrow model filters on an indexed column; the wide
  model needs a different column per metric and cannot be expressed as one clean grouped query.
- Bundles are partial. Wide rows would be sparse with NULLs, and `AVG` over a nullable column
  silently changes meaning depending on how many sensors report that metric.
- A sixth metric type is a new enum constant, not an `ALTER TABLE` on a 100M-row table.

**Correction made during M1.** This entry originally claimed a sixth metric type would be "a new
enum constant, not an `ALTER TABLE`". Slightly overclaimed: the schema as built carries a CHECK
constraint listing valid metrics, so a new metric needs a one-line constraint swap too. The
contrast with the wide model still holds and is still the point — swapping a constraint
(instant with `NOT VALID`) is in a different class from adding a column to a 100M-row table —
but the honest phrasing is "a cheap migration", not "no migration".

**Cost we accepted.** ~4x the row count: ~346k rows/day, ~126M/year. At this volume Postgres with
the covering indexes is comfortable. If it stopped being comfortable the answer is monthly range
partitioning on `recorded_at`, not a change of model — recorded as OI-05.

**Reversibility.** Low. This is the decision most expensive to change later, which is why it is
argued rather than assumed.

---

### DEC-003 — PostgreSQL rather than a time-series database
**Milestone:** M0 · **Status:** Accepted

**Context.** This is time-series data, and TimescaleDB/InfluxDB are the obvious reach.

**Decision.** Plain PostgreSQL.

**Why.** The arithmetic does not justify it: ~1 write/sec average, ~126M rows/year. That is
ordinary OLTP volume. A time-series extension buys automatic partitioning and continuous
aggregates we do not yet need, at the cost of an extension the reviewer must install and that we
would then be expected to defend in depth.

**Trigger to revisit.** If M5 shows the all-sensors 30-day aggregate is too slow, the first move
is a rollup table, and TimescaleDB's continuous aggregates become the natural next step.

---

### DEC-004 — Dedup key is `(sensor_id, metric, recorded_at)`, not sensor + value
**Milestone:** M1 · **Status:** Accepted · **Supersedes an instruction given to us**

**Context.** The brief we worked from said: "To prevent duplicates each payload will be
timestamped, and we will index the sensor id and value."

**Challenge.** Including `value` in a uniqueness key is incorrect:
- Two legitimate readings routinely share a value. 8.4 °C at 09:00 and 8.4 °C at 09:05 are both
  real. A unique key of `(sensor, value)` rejects the second.
- Add the timestamp and `value` becomes redundant — `(sensor, metric, recorded_at)` is already
  unique, so `value` only widens the index.
- No requirement queries by value, so an index on it is write cost with no read benefit.

**Decision.** `UNIQUE (sensor_id, metric, recorded_at)` with `INSERT ... ON CONFLICT DO NOTHING`.
`metric` is in the key because one bundle legitimately produces several rows sharing a sensor and
a timestamp.

**Consequence.** Ingestion is idempotent, which is what the retry and backfill scenarios actually
need. A replayed payload is a no-op, reported as `duplicatesIgnored` rather than an error.

---

### DEC-005 — `statistic` is a parameter defaulting to `AVG`
**Milestone:** M3 · **Status:** Accepted

Resolves the brief's internal contradiction (A1). `AVG` as the default makes the brief's own
example query work with no `statistic` supplied.

---

### DEC-006 — Unspecified date range means the trailing 24 hours
**Milestone:** M3 · **Status:** Accepted

Resolves A2. Chosen over "newest single reading" to keep one response shape and keep MIN/MAX/SUM
meaningful. `sampleCount` is returned so a thin aggregate is visible rather than misleading.

**Known limitation.** A 24-hour sensor contributes one sample to the default window. Correct,
but worth saying out loud.

---

### DEC-007 — Two timestamps: `recorded_at` and `received_at`
**Milestone:** M1 · **Status:** Accepted

Measurement time versus storage time. Required to tell a legitimate backfill from a late
duplicate, and to keep sensor-health logic honest — health keys off `recorded_at`, so a sensor
dumping six-hour-old data does not look healthy merely because bytes arrived.

---

### DEC-008 — Batch capped at 1,000 bundles, `207` for partial success
**Milestone:** M2 · **Status:** Accepted

A bounded batch covers the offline-backfill scenario without unbounded memory exposure.
`207 Multi-Status` with per-index errors means one bad reading in a 500-item dump does not
discard the other 499. Over the cap is `413` naming the limit, never a silent truncation.
Unbounded dumps: OI-01.

---

### DEC-009 — Staleness as a multiple of each sensor's expected interval
**Milestone:** M4 · **Status:** Accepted

`1.5x` → LATE, `3x` → DOWN. One rule covers a 5-minute and a 24-hour sensor without
special-casing; a fixed threshold cannot. Interval is per-sensor data, so a third reporting
cadence needs no code change.

---

### DEC-010 — All timestamps stored and compared in UTC
**Milestone:** M1 · **Status:** Accepted

`TIMESTAMPTZ` throughout, `Instant` in Java, ISO-8601 with offset on the wire. Ireland observes
DST; storing local time would make a date-range query ambiguous twice a year. Explicitly tested
across a DST boundary in M3 rather than assumed.

---

### DEC-011 — Testcontainers against real Postgres, no H2
**Milestone:** M0 · **Status:** Accepted

`ON CONFLICT`, partial/covering indexes, and real concurrency behaviour are the load-bearing
parts of this design. H2 emulates them differently or not at all, so H2-green tests would prove
nothing about the thing most likely to be wrong. Cost: tests need Docker. Stated in the README.

---

### DEC-012 — Retain 35 days, derived from the maximum query span
**Milestone:** M1 / M3 · **Status:** Accepted · **Raised by:** author, refined in review

**Context.** The brief is silent on retention, so the default plan kept readings forever
(~126M rows/year). The author observed that since the maximum queryable span is one month, data
older than roughly that can never be returned, so retaining it is waste.

**Challenge applied.** The original form of the argument — "max query range is a month, so keep
five weeks" — conflates two different things. The brief bounds the *length* of a query window,
not its *recency*: a request for 1–31 March is a valid 31-day span even in December. So the
premise does not by itself justify deleting old data; it only justifies deleting data **if the
API also refuses to be asked for it**.

**Decision.** Retain 35 days **and** reject queries whose `from` precedes the horizon with a 400
naming it. Retention is derived in configuration (`retention.days = max-span-days + buffer`)
rather than set independently, and contradictory values fail at startup.

**Why the guard is the load-bearing half.** Deleting without the guard turns a storage policy
into a correctness bug: a query for six months ago would return `[]`, which is indistinguishable
from "this sensor reported nothing then". A wrong answer that looks like a valid one is worse
than an error, because nothing surfaces it.

**Why 35 and not 31.** Four days of slack absorbs the cleanup job's cadence (a daily job leaves
up to 24 h of over-retention), late-arriving backfill, and timezone edges.

**Consequence.** Steady state ~12M rows / ~2.5 GB with indexes, reached at day 35 and constant
thereafter. This converts the worst-case query from *unbounded and growing* to *bounded and
constant*, which substantially weakens the case for partitioning (OI-07) and rollups (OI-06).

**Trade-off accepted.** Historical analysis beyond 35 days becomes impossible. For a weather
service that is a real loss, and a production system would archive to cold storage (Parquet on
object storage) before deleting rather than discarding outright. Noted in OI-05.

---

### DEC-013 — Ingest rejects readings older than the retention horizon
**Milestone:** M2 · **Status:** Accepted

**Context.** With retention in place, a sensor offline for 50 days backfills readings that are
already past the horizon.

**Decision.** Reject them per-bundle with reason `OUTSIDE_RETENTION_WINDOW`, reusing the existing
`207` partial-success machinery (DEC-008). In-window bundles from the same batch still persist.

**Why.** Storing them writes rows that no query can return and that the cleanup job deletes on its
next run. Rejecting also tells the operator their sensor was offline long enough to lose data —
information that silently accepting would hide. This mirrors the existing future-timestamp guard:
we accept what we can serve, and we serve what we accept.

---

### DEC-014 — Spring Boot 3.5.16, not the current 4.x major
**Milestone:** M0 · **Status:** Accepted

**Context.** At scaffold time the current release was Spring Boot 4.2.1; the latest 3.x was
3.5.16. Both baseline Java 17. The one compatibility risk worth checking — springdoc for the
OpenAPI work in M6 — was cleared: springdoc 3.3.0 supports Boot 4.

**Decision.** 3.5.16.

**Why.** In a timeboxed build the deciding factor is depth of worked examples for the exact
combination in use — Testcontainers + Flyway + JPA + Actuator. That is deepest on 3.x, so time
goes into the domain rather than into integration friction. 3.5.x remains in active support.

**Cost accepted.** Being one major behind invites "why not 4?". The answer is this entry: a
deliberate risk trade, not inattention. Nothing in the design depends on Spring Framework 7.

---

### DEC-015 — Sensors are pre-registered; they cannot self-register on first reading
**Milestone:** M1 · **Status:** Accepted

**Context.** Ingestion could create a sensor row on first sight of an unknown `sensorId`
(convenient) or require it to exist already (strict). The architecture seeds 500 via Flyway and
M2 returns 404 for unknown IDs, but the reasoning was never written down — so the behaviour
looked incidental rather than chosen. This entry closes that gap.

**Decision.** Pre-registration. An unknown `sensorId` is a `404`, never an implicit insert.

**Why.**
- Auto-creation makes the fleet unbounded and attacker-controlled: anyone who can POST can mint
  sensors, and a typo'd ID silently becomes a new "sensor" rather than an error the operator sees.
- Sensor health (M4) depends on `expected_interval_seconds`, which a reading cannot supply. An
  auto-created sensor would have no interval and so could never be found missing — the exact
  failure the observability work exists to catch.
- A typo'd ID failing loudly is the behaviour an operator wants from a third-party fleet.

**Cost accepted.** Adding sensor 501 currently needs a migration — see OI-08.

---

### DEC-016 — The unique constraint and the covering index are one index
**Milestone:** M1 · **Status:** Accepted · **Changed from the original design**

**Context.** The architecture document originally specified a `UNIQUE (sensor_id, metric,
recorded_at)` table constraint *plus* a separate covering index on the same three columns with
`INCLUDE (value)`. Writing the migration made the duplication obvious: a unique constraint *is*
an index, so that design maintains two near-identical B-trees on every insert.

**Decision.**
`CREATE UNIQUE INDEX uq_reading_dedup ON reading (sensor_id, metric, recorded_at) INCLUDE (value)`.

**Why it works.** PostgreSQL 11+ permits `INCLUDE` columns on a unique index: uniqueness is
enforced on the key columns only and the included column rides along in the leaf. `ON CONFLICT
(sensor_id, metric, recorded_at)` infers against the key columns and is unaffected. One index
therefore gives idempotent ingestion *and* an index-only scan for per-sensor aggregates.

**Consequence.** Two indexes on `reading` instead of three, and one less to maintain per write.
Asserted by a test that reads `pg_indexes`: an index described only in a document is not an index.

---

### DEC-017 — Value finiteness is enforced by the database, not only the application
**Milestone:** M1 · **Status:** Accepted

**Context.** `MetricType.accepts()` already rejects NaN, infinities and out-of-range values, so a
database constraint is redundant for as long as the application is correct.

**Decision.** Add `ck_reading_value_finite` anyway.

**Why.** The failure mode is uniquely bad. PostgreSQL stores NaN without complaint and orders it
as equal to itself, and one stored NaN makes every SUM and AVG over any range containing it
return NaN. That is silent, retroactive corruption of query results from a single row, and
nothing reports it — the API keeps returning 200 OK with a meaningless number. Constraints are
cheap; this class of bug is not.

A test drops the constraint, inserts a NaN beside a good reading, asserts the average comes back
NaN, then restores it. The demonstration is the justification.

**Not extended to the per-metric ranges.** Those stay in the enum alone: range limits are policy
and will plausibly change, whereas finiteness is arithmetic and will not.

---

### DEC-018 — Validate everything first, then write what survived
**Milestone:** M2 · **Status:** Accepted · **Supersedes the written plan**

**Context.** The plan called for a transaction per bundle, so that one invalid bundle in a
500-item backfill could not roll back the 499 good ones.

**Decision.** Validate the entire request up front, collect the rows that passed, and write
those in a single batched statement.

**Why it is better than the planned approach.** It gives the same guarantee for less: nothing
invalid ever reaches SQL, so there is nothing to roll back, and the survivors go in as one
batch rather than 500 transactions. Per-bundle transactions would also have made the sensor
lookup per-bundle; instead one query resolves every sensor in the request.

**The failure mode this leaves.** A row that passed application validation but is still refused
by the database would fail the whole request. That can only happen if the validation rules and
the schema constraints disagree — a systemic bug, for which failing loudly is correct and
partial success would be a disguise. `MetricTypeSchemaTest` exists to keep those two in step.

---

### DEC-019 — A repeated JSON key is an error, not a last-one-wins
**Milestone:** M2 · **Status:** Accepted

**Context.** `{"TEMPERATURE": 8.4, "TEMPERATURE": 22.1}` is accepted by Jackson's defaults,
which silently keep the last value.

**Decision.** Enable strict duplicate detection; such a body is a 400.

**Why.** The two values contradict each other and there is no principled way to choose. Keeping
the last would store one real reading and discard another with nothing recorded to say it
happened. For a service whose entire purpose is measurement, a silent arbitrary choice between
two measurements is worse than a refusal the client can see and fix.

**Implementation note.** Must be `JsonParser.Feature.STRICT_DUPLICATE_DETECTION`; Spring's
`Jackson2ObjectMapperBuilder` does not recognise the newer `StreamReadFeature` equivalent and
fails at context startup if given it (F-07).

---

### DEC-020 — A byte limit as well as a batch cap
**Milestone:** M2 · **Status:** Accepted

**Context.** The batch cap of 1000 bundles appeared to bound the work a request can cause.

**Decision.** Add a servlet filter refusing bodies over 4 MiB by `Content-Length`, ahead of the
parser.

**Why the cap alone is not enough.** The cap is checked *after* Jackson has deserialised the
whole array — so a 50 MB body is fully materialised in heap before anything counts the bundles.
The cap limits work done on a request; only a byte limit limits the memory to receive it.
Tomcat's own `maxPostSize` does not apply, covering form-encoded bodies rather than JSON.

**Known weakness, since fixed.** A chunked request sends no `Content-Length` and so slipped
past this check (F-08). Closed in M2a by DEC-022; the `Content-Length` branch remains as a fast
path, not as the enforcement.

---

### DEC-021 — HTTP status is derived from what happened, not from whether the call "worked"
**Milestone:** M2 · **Status:** Accepted

**Decision.** `400` nothing usable · `207` partly stored, partly refused · `201` all stored,
something new · `200` all accepted, all already held.

**Why 207 matters.** A backfill where one bundle in 500 is bad is neither a success nor a
failure, and reporting it as either loses information the client needs. A flat `201` hides the
rejection; a `400` implies the other 499 were discarded, which would prompt a client to resend
everything. `207` with a per-index `rejected` array says exactly what landed.

**Why 200 is distinguished from 201.** A sensor resuming an interrupted backfill needs to tell
"you already had this" from "I stored this" to know where to resume. Both are successes; only
one created anything.

---

<!-- Append new decisions here at each milestone's Reflect step. -->

---

### DEC-022 — The byte cap is enforced by counting, not by trusting the client
**Milestone:** M2a · **Status:** Accepted

**Context.** DEC-020 added a byte cap read from `Content-Length`. F-08 recorded the hole: a
chunked request declares no length, so the cap could not fire, and the body reached Jackson
unbounded. A hostile client does not have to be clever to exploit that — it has to omit a header.

**Decision.** Wrap the request body in a `FilterInputStream` that counts bytes and throws
`RequestBodyTooLargeException` on the read that crosses the limit. Both `getInputStream()` and
`getReader()` are wrapped, so the limit holds for the body rather than for one route to it. The
`Content-Length` check stays in front as a fast path.

**Why keep both.** They do different jobs. The declared-length check refuses a well-behaved
client without reading a byte and can tell it the exact size it sent. The counter is what makes
the cap true. Keeping only the counter would make every honest oversized upload pay for 4 MiB of
transfer before being told; keeping only the header check is what F-08 was.

**Why an `IOException` and not a `RuntimeException`.** It is thrown from `InputStream.read`,
where the contract already permits exactly that type, and a servlet container is entitled to
assume a read either returns bytes or fails with an `IOException`. The price is that it does not
reach the exception handler as itself: Spring's message converter rewraps it as
`HttpMessageNotReadableException`, so the handler walks the cause chain. Both arrival routes are
handled rather than guessing which fires, because which one fires depends on where in the body
the limit was crossed.

**What the two paths report.** The declared path states the exact size; the counted path states
only that the limit was exceeded, because the stream stopped before the body's true length was
ever observed. Fabricating a number for symmetry would make one of the two messages a lie.

**Measured.** A 50 MiB chunked body is refused in 0.25 s with ~33 MiB never transmitted (F-11).

**Cost accepted.** Tomcat closes the connection after an incomplete read, so keep-alive is lost
for that connection. The response is delivered first, which is what matters; the alternative —
reading the whole body to keep the connection warm — defeats the purpose of the cap.

---

### DEC-023 — The query window is half-open
**Milestone:** M3 · **Status:** Accepted

**Context.** A range needs a rule for readings landing exactly on a bound.

**Decision.** `[from, to)` — a reading at `from` is included, one at `to` is not.

**Why.** A UI paging a month day by day issues windows that meet at midnight. With a closed
upper bound a reading at exactly midnight falls in both days, so a daily rainfall chart
overstates every boundary reading and the twelve bars do not sum to the month. Half-open makes
adjacent windows a partition. Sensors on a 5-minute cadence report exactly on the minute, so
boundary hits are routine rather than theoretical.

**Cost.** A caller wanting an inclusive upper bound must add one unit. Stated in the API docs
and pinned by a test that places readings on both bounds.

---

### DEC-024 — An unknown sensor is a 404, never an empty 200
**Milestone:** M3 · **Status:** Accepted

**Context.** "No such sensor" and "that sensor reported nothing in this window" have the same
shape — an empty result set.

**Decision.** Requested sensor ids are checked against the register before the aggregate runs.
An unknown one is a 404 listing every unknown id. The same principle drives the retention guard
(DEC-012) and the unknown-metric 400.

**Why.** A UI that cannot tell the two apart draws a confident, clean "no data" chart for a
sensor id that was simply mistyped, and nothing anywhere says otherwise. This is the quiet class
of failure the whole design is aimed at: not a crash, but an answer that looks right. The
protocol is the only place the distinction can be made.

**Consequence, stated plainly.** An empty `results` array now means exactly one thing: those
sensors genuinely reported nothing in that window. That is the property that makes the response
safe to render.

**Cost.** One extra statement per query that names sensors — measured, not assumed (F-14).

---

### DEC-025 — Computed statistics are rounded; selected ones are not
**Milestone:** M3 · **Status:** Accepted

**Context.** An average of doubles comes back as `8.420000000000002`, which reads as a defect.

**Decision.** `AVG` and `SUM` are rounded to two decimal places in SQL, in `numeric`. `MIN` and
`MAX` are returned exactly as stored.

**Why the two differ.** MIN and MAX *select* a reading a sensor actually sent; AVG and SUM
*compute* a new number. Rounding a computed value removes an artefact of binary floating point.
Rounding a selected value misreports a measurement — a stored 3.125 °C returned as 3.13 °C is
simply a different reading from the one the sensor sent. The distinction is modelled on
`Statistic.selectsAnActualReading()` rather than left to the caller to infer.

**Why in SQL rather than Java.** Casting to `numeric` rounds in base 10, which is the base the
two decimal places are expressed in. Rounding a binary double in Java rounds twice and can still
print 8.41 for a true 8.415.

---

### DEC-026 — Filter lists are bound as arrays, not assembled into `IN` clauses
**Milestone:** M3 · **Status:** Accepted

**Context.** The aggregate takes optional lists of sensor ids and metrics. The usual approach
builds `IN (?, ?, ?)` with one placeholder per element.

**Decision.** One fixed SQL string using `= ANY(?)`, with each list bound as a single `text[]`.

**Why.** Three reasons, in order of weight. The SQL text no longer varies with user input, so
there is one statement to review rather than a family of them generated at runtime — and this is
the one query in the service where injection could be introduced, so that matters more here than
anywhere else. PostgreSQL can reuse one prepared plan for every request instead of planning per
list length. And an empty list is a non-case rather than the syntax error `IN ()` would be, which
is what makes "no filter means all" expressible without a second code path.

**Note.** The only interpolated token in the whole statement is the aggregate function name, from
`Statistic.sqlFunction()` — a value derived from an enum constant parsed before it reaches the
repository, so the only four strings that can ever reach that slot are `min`, `max`, `sum` and
`avg`. Verified by test, not by inspection (F-15).

---

### DEC-027 — A `to` in the future is accepted, neither clamped nor refused
**Milestone:** M3 · **Status:** Accepted

**Context.** A client may send a `to` slightly ahead of our clock.

**Decision.** Accept it and echo it. Do not clamp it to now, and do not reject it.

**Why not reject.** A client computing "end of today" in Irish local time is legitimately a few
hours ahead of UTC. Refusing that would be hostile to an ordinary, correct client.

**Why not clamp.** Clamping shrinks the span, which can push a valid request below the one-day
minimum and turn a good query into a 400 — a rule firing on a value the caller never sent.

**Why it is safe.** The response echoes the window it answered, so nothing is hidden; the future
part of the range simply holds no rows. The minimum-span rule is from the brief, not a safety
control, and a future `to` yields less data rather than more, so there is nothing to protect
against.

---

### DEC-028 — The clock is truncated to the second before a window is derived from it
**Milestone:** M3 · **Status:** Accepted

**Context.** Found in M3's Break step (F-13): default queries echoed
`2026-12-17T19:57:55.365914052Z`.

**Decision.** Truncate the clock reading to the second inside `QueryRange.resolve`, before
defaults, span arithmetic or the horizon are computed from it.

**Why.** Nanosecond precision in an echoed window means two requests a millisecond apart report
different windows, so no response can be cached, compared or used as a chart label. Truncating in
the one place the clock is read keeps every value derived from it consistent.

**Cost.** The newest fraction of a second is excluded from a default query — below the resolution
of any sensor in this fleet, which reports at best every five minutes.

---

### DEC-029 — A bundle must name each metric exactly once, however it spells it
**Milestone:** M3a · **Status:** Accepted · **Origin:** external review

**Context.** DEC-019 added strict JSON duplicate-key detection and was written up as the guard
against a bundle contradicting itself. It is not sufficient, and the gap is instructive: Jackson
compares **raw** keys, while `MetricType.parse` is deliberately case-insensitive. So
`{"TEMPERATURE":8.4,"temperature":22.1}` passed the guard as two distinct keys and collided only
after normalisation.

**What actually happened.** Both rows were built, the second hit
`ON CONFLICT (sensor_id, metric, recorded_at) DO NOTHING`, and the service answered
`201 {"accepted":1,"duplicatesIgnored":1,"rejectedCount":0}`. A real reading was destroyed and
reported as a routine replay. Worse than losing it quietly: `weather.readings.duplicates` is the
counter an operator reads as "sensors are retrying", and it was being incremented by data loss.

**Decision.** Group a bundle's raw keys by the metric they parse to, and reject every key of any
metric named more than once, with reason `DUPLICATE_METRIC`. Both values go, because there is no
basis for choosing between two contradictory readings for one instant. The rest of the bundle is
unaffected.

**Why not make parsing case-sensitive instead.** That would reject `temperature`, which real
third-party firmware sends. Lenient parsing of input is right; the bug was the collision, not the
leniency.

**Why reject even when both values agree.** Merging identical values is lossless, but it makes a
payload's validity depend on its data — the same request accepted or refused according to the
numbers it carries. A flat rule is easier to document and to rely on.

**What this says about the earlier design.** Two guards were each correct and the gap was between
them. `ON CONFLICT DO NOTHING` is the right dedup primitive and strict key detection is the right
parse guard; neither is wrong, but "absorb a duplicate silently" and "two keys may denote one
metric" compose into silent data loss. Worth remembering that a guard's blind spot is rarely
inside the guard.

---

### DEC-030 — The ingestion error body is not RFC 7807, deliberately
**Milestone:** M3a · **Status:** Accepted · **Origin:** external review

**Context.** Every error in the service is `application/problem+json`, except the 400 from an
ingestion where nothing was usable, which returns an `IngestResponse` as `application/json`.

**Decision.** Keep it, and state it rather than let a client discover it.

**Why.** A rejected ingestion is not one problem with the request; it is a per-item report
carrying an index, a reason and a detail for every bundle or metric refused — and the body shape
is identical whether the outcome was 201, 207 or 400. Only the status differs. Forcing it into a
`ProblemDetail` would either lose the per-item detail or smuggle it into an extension property,
and a client would then parse two different shapes depending on how many items happened to fail.

**Cost accepted.** One inconsistency with the rest of the API, now documented in the controller
and the README. A client branching on content type must special-case ingestion.

---

### DEC-031 — `Sensor.active` governs expectation, not authorisation
**Milestone:** M3a · **Status:** Accepted · **Origin:** external review question

**Context.** `active` is never checked at ingestion, so a decommissioned station's readings are
still stored. A reviewer asked whether that was intended; the javadoc implied it but the decision
was never written down.

**Decision.** Intended. `active` means "we expect this sensor to report", and it drives the
staleness checks in M4 — it is not a permission to send data.

**Why.** The two questions are genuinely separate. A sensor decommissioned today may still hold a
fortnight of cached readings that are perfectly real, and refusing them would discard history to
enforce a flag about the future. Equally, silence from an inactive sensor must not raise an alert,
which is exactly what the flag is for.

**Consequence, stated plainly.** Readings from an inactive sensor are stored and *do* appear in
query results, because they are real measurements. What changes is that nobody is paged when the
sensor stops. If the flag were ever needed as an authorisation control, that is a different
feature and belongs with OI-03 (authentication), not here.

---

### DEC-032 — Actuator listens on its own port, because a port needs no authentication
**Milestone:** M3a · **Status:** Accepted · **Supersedes:** the first fix for F-19

**Context.** F-19 found `/actuator/health` serving the absolute deployment path, free disk
capacity and the database product to any unauthenticated caller. The first fix was
`show-details: when-authorized`.

**Why that first fix was wrong.** The user then confirmed authentication is out of scope (OI-03).
With no security starter, nothing can ever *be* authorised, so `when-authorized` is permanently
equivalent to `never`. It bought safety by removing the diagnostics the endpoint exists for: a
bare `{"status":"DOWN"}` tells an operator nothing about which component failed, which is the one
question health is asked. A control that only works by disabling the feature is not a control.

**Decision.** Move the whole actuator to `management.server.port: 9090`. Restore
`show-details: always`. `docker-compose.yml` publishes 9090 with a comment saying production
removes that line.

**Why this is the right shape of answer.** Authentication is one way to express "only some callers
may see this"; a network boundary is another, and it is the one available when auth is out of
scope. Deployed without the port mapping, every actuator endpoint is unreachable from outside
while remaining fully available to a sidecar, a scraper or anything else inside the network. It
needs no library, no filter chain and no credentials to enforce, and — the point that matters for
a demo — it does not quietly stop being correct because OI-03 was never implemented.

**It also closes the larger half of the same hole.** The review flagged health. Fixing it showed
`/actuator/prometheus` was equally public, and the full metric set is considerably more revealing
than health ever was: request rates, error counts, JVM internals, every counter this service
defines. One port move covers both, and every endpoint added later.

**Verified by test, on real sockets.** `ManagementPortTest` asserts actuator is absent from the
API port, present with details on the management port, that the API is unaffected, and that the
two ports actually differ — the last because a misconfiguration putting them back together would
make every other assertion vacuously true.

**Verified against a production-shaped deployment**, not only by unit test. Running the stack from
a compose file with the 9090 mapping deleted, `docker ps` reports `0.0.0.0:8080->8080/tcp,
9090/tcp` — exposed but unpublished. From the host: the API answers 200 and both actuator
endpoints are unreachable. From inside the container network: full health with component details.
That is the control working, rather than the control being described.

**Cost accepted.** Two ports to operate instead of one, and a README that must say which is which.

---

### DEC-033 — JPA manages the sensor register; readings are SQL
**Milestone:** M3b · **Status:** Accepted · **Origin:** external review question

**Context.** A reviewer asked the fair question: "Why is JPA here at all?" Ingestion is
`JdbcTemplate.batchUpdate`, aggregates are native SQL, `ReadingRepository` was an empty unused
interface, and three Hibernate tuning properties were set on a path nothing writes through. On
that evidence the whole of Hibernate was present to validate a schema Flyway already owns.

**Decision.** Keep JPA for `Sensor` and delete everything it was not earning. `ReadingRepository`
is gone. The `Reading` entity stays, with its only job stated plainly in its javadoc:
`ddl-auto=validate` drift detection. `hibernate.jdbc.batch_size` and `order_inserts` are gone,
having been inert.

**The line, and why it falls there.** The sensor register is a small mutable set of 500 rows with
identity, lifecycle and relationships — the thing an ORM is genuinely good at. Readings are an
append-only time series written in batches and read only as aggregates, where an ORM is at best
irrelevant and at worst an invitation to load 12 million rows into the JVM to average them. Using
both, with the boundary drawn on what each is good at, is a smaller claim than using one
everywhere and easier to defend than either purist position.

**What was actually wrong before this.** Not the presence of JPA — the dead code and the inert
configuration around it, which made it look like the ORM was carrying the write path when it was
carrying nothing. Configuration that appears load-bearing and is not is worse than no
configuration, because the next reader budgets for behaviour that does not exist.

---

### DEC-034 — Virtual threads are switched off
**Milestone:** M3b · **Status:** Accepted · **Origin:** external review question

**Context.** `spring.threads.virtual.enabled: true` was set with the comment "ingestion and query
are I/O-bound". A reviewer asked what the pinning story was, given a blocking JDBC pool and no
Hikari sizing anywhere.

**Decision.** Remove the flag.

**Why.** There is no load to justify it. 500 sensors, 300 of them on a five-minute cadence, is
about one request a second at peak — a figure this project already computed in its own
requirements analysis and then failed to apply here. Tomcat's platform threads handle that without
noticing.

**And the flag was not free.** With virtual threads over a blocking pool, Hikari's default of ten
connections becomes the real concurrency ceiling, with carrier-blocked tasks queueing behind it
effectively unbounded. That is a question to have an answer for, not a benefit to claim, and
answering it properly would mean sizing the pool against a load that does not exist.

**The general form.** The flag was enabled because it is modern and the workload is nominally
I/O-bound, which is true and irrelevant. A performance switch with no measured load behind it is
decoration, and decoration that changes failure modes under contention is worse than none.

---

### DEC-035 — Sensor health is computed on demand; there is no scheduled job
**Milestone:** M4 · **Status:** Accepted

**Context.** The plan specified a `@Scheduled` job classifying every sensor every 60 seconds,
caching the result for the endpoint and the gauges. Its own entry named the risk: "the scheduler
swallowing an exception and never running again is a classic silent failure."

**Decision.** No scheduler. Health is one `LEFT JOIN` aggregate evaluated when something asks —
the endpoint on request, the gauges when Prometheus scrapes.

**Why.** The cache would have existed to avoid work that costs nothing: one indexed aggregate over
500 rows. In exchange it adds a background thread whose documented failure mode is worse than the
problem it solves — a dead scheduler serves a stale cache that looks healthy, so the first symptom
of the alerting being broken is no alerts, which is indistinguishable from nothing being wrong.
Asking the question when somebody asks it cannot silently stop working.

**What replaces the heartbeat.** The scrape is the heartbeat. Prometheus already polls every 15 to
60 seconds, so binding the gauges to functions re-checks the fleet on that cadence with no thread
and no cached state. The alerting story is unchanged: `weather_sensors_down > 0` is a rule.
Pinned by a test that moves a sensor back on schedule and asserts the gauge follows, which a
cached value would fail.

**Cost accepted.** One query per scrape, and the endpoint pays for its own answer. If the fleet
grew to a size where that mattered, the fix is a materialised view or a cache with an explicit
staleness timestamp in the response — not an invisible background job.

---

### DEC-036 — Fleet health returns 200 even when the fleet is broken
**Milestone:** M4 · **Status:** Accepted

**Context.** The plan also specified a custom Actuator `HealthIndicator` (`sensorFleet`) that goes
DOWN when any sensor is DOWN.

**Decision.** Dropped, and `/api/v1/sensors/health` always returns 200.

**Why.** `/actuator/health` is what a load balancer or orchestrator polls to decide whether to keep
an instance in rotation. Wiring sensor status into it means a flat battery in a Galway weather
station takes the whole service out of service — and since all 500 sensors are third-party
hardware we do not operate, it hands strangers a switch that restarts our application.

**And the status code would say the wrong thing.** A sensor being down is this endpoint *working*:
the request succeeded and the answer is bad news. A 503 conflates "the fleet has a problem" with
"this service has a problem", leaving a poller unable to tell a genuine outage from weather
hardware behaving the way weather hardware does. The fleet's condition belongs in the body, where
it can be counted; the service's condition belongs in the status code.
