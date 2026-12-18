# 05 — AI Collaboration Log

The brief states that the author must fully own the submitted code and be able to discuss it in
depth. AI was used as a tool throughout. This log records **where its output was wrong,
incomplete, or challenged**, so that ownership is demonstrable rather than claimed.

Entry format: what was asked, what came back, what was wrong with it, what was done instead.

---

## Session 1 — Requirements analysis and planning (2026-12-18)

### L-01 — Clarified the brief's internal contradiction before planning around it

The brief says both "the application should return the average value for these metrics" and "the
statistic for the metric: min, max, sum or average". Rather than silently picking one, the
contradiction was surfaced, both readings written down (A1), and resolved as a parameter
defaulting to `AVG` — which satisfies both. **Recorded so the interview answer is a reasoned
resolution, not an unnoticed ambiguity.**

### L-02 — Challenged the instruction to "index the sensor id and value"

The operational framing supplied for this project specified indexing sensor ID and value for
duplicate prevention. This was pushed back on:

- Two genuine readings routinely share a value; uniqueness on value rejects real data.
- With a timestamp in the key, `value` is redundant — `(sensor, metric, recorded_at)` is already
  unique.
- No requirement queries by value, so the index is pure write cost.

The `metric` column also had to be added to the key, which the original framing missed: one
bundle produces several rows sharing a sensor and a timestamp. Result: DEC-004.

**This is the clearest example of the stated instruction being wrong and being corrected rather
than implemented.**

### L-03 — Rejected the reflex to reach for a time-series database

Time-series data invites TimescaleDB/InfluxDB. The volume was computed instead of assumed:
~1 write/sec, ~126M rows/year — ordinary OLTP. Plain Postgres was chosen, with a written trigger
condition for revisiting (DEC-003). **The arithmetic was done first; the tool was chosen second.**

### L-04 — Made the "latest data" default an explicit decision

"If not specified, the latest data should be queried" has at least three readings. All three were
written out with trade-offs before one was chosen (A2 / DEC-006), including the accepted downside
that a daily-reporting sensor contributes one sample to a 24-hour window.

### L-05 — Chose real Postgres over H2 for tests, accepting the cost

H2 is the path of least resistance. It was rejected because the load-bearing parts of this design
— `ON CONFLICT`, covering indexes, concurrent-insert behaviour — are exactly what H2 emulates
differently. H2-green tests would prove nothing about the most likely bug. Cost (Docker required)
accepted and documented (DEC-011).

### L-06 — Required that each milestone try to break the code before moving on

Standard AI-assisted flow is build → test the happy path → move on. The plan instead makes an
adversarial "Break" step a mandatory exit gate on every milestone, with concrete attack cases
written **before** the code exists, so they cannot be retrofitted to whatever was built.

### L-07 — Caught a submission-hygiene problem

The brief requires a randomly named public repository with no reference to the hiring company.
Two consequences were flagged that are easy to miss: the local directory name must not become the
remote repository name, and the challenge PDF itself names the company and must be `.gitignore`d
rather than committed to a public repo.

---

---

## Session 2 — Data retention (2026-12-18)

### L-08 — Author proposed retention; review found the premise incomplete, not wrong

**Asked.** The author raised that if the maximum query range is one month from the latest date,
only about five weeks of data need to be kept, and proposed noting a cleanup job as a future
improvement rather than building it.

**Problem with the premise as stated.** The brief bounds the *length* of a query window
("between one day and a month"), not how far back it may start. A request for 1–31 March is a
valid 31-day span even if today is December. "Max span is a month" therefore does not on its own
license deleting older data — it only does so if the API also stops accepting queries that reach
past the horizon.

**Why that distinction matters rather than being pedantry.** Implementing the deletion without
the query guard produces a *silent* fault: a query for six months ago returns an empty result
identical to "this sensor reported nothing then". An empty-but-plausible answer is worse than an
error, because nothing surfaces it to the caller or to us.

**Done instead.** The proposal was adopted with the guard added, and retention derived in
configuration from the max span rather than set as an independent constant so the two cannot
drift. Ingestion got the matching guard (DEC-013). The cleanup job itself stays out of scope as
the author intended — but the *guards* moved into scope, because they are what make the eventual
deletion safe.

**Net effect.** The author's instinct materially improved the design: it converts the worst-case
query from unbounded-and-growing (~126M rows/year) to bounded-and-constant (~12M rows), which in
turn weakens the case for partitioning and rollups. The review's contribution was establishing
*what else* has to be true for it to be safe.

**Raised:** DEC-012, DEC-013; OI-05 rewritten, OI-06 and OI-07 downgraded.

**Worth noting as method.** This is the collaboration running in the opposite direction from
L-02: there the stated instruction was corrected, here an author proposal was accepted and
tightened. Both are recorded because "the AI agreed" and "the AI objected" are equally weak
evidence on their own — what matters is the argument that settled it.

---

---

## Session 3 — M0 scaffold (2026-12-18)

### L-09 — Planning docs named a framework version from memory; the registry disagreed

**What happened.** The architecture document specified "Spring Boot 3.x", written from the
model's training data without checking. A pre-M0 audit queried Maven Central directly: the
current release was **4.2.1**, with 3.5.16 the latest 3.x. The docs were not wrong so much as
unverified — and "3.x" had quietly become "one major behind" without anyone deciding that.

**Done instead.** Checked the actual Java baseline of both parents (17, identical) and the one
dependency likely to lag a Spring major — springdoc, needed for M6 — before choosing. 3.5.16 was
then selected *deliberately* for ecosystem depth and recorded as DEC-014, so the version is now a
defended choice rather than a default inherited from a stale training corpus.

**Method note.** Any version number, API or library claim an assistant produces is a memory of
the past, not a fact about the present. Every such claim in this project was checked against the
registry before it reached the build.

### L-10 — Audit found behaviour specified but the decision unrecorded

**What happened.** Asked whether anything was open before starting M0, a review of the documents
found that sensor provisioning had *behaviour* defined in two places — 500 sensors seeded by
migration, unknown IDs rejected with 404 — but no entry anywhere explaining why self-registration
was refused. Consistent, but it would have read as an accident in an interview rather than a
choice.

**Done instead.** Wrote DEC-015 with the actual argument (auto-created sensors have no expected
reporting interval, so they could never be detected as missing — defeating the observability
work), and logged the consequence it creates as OI-08.

**Why this matters as method.** The gap was not a contradiction, so no test and no build would
ever have caught it. Only reading the documents against each other surfaced it. This is the case
for the Reflect step existing as a distinct phase rather than being folded into "write the code".

### L-11 — Implementation improved on the written design

**What happened.** The plan specified that contradictory retention and max-span configuration
should "fail fast at startup". While writing `WeatherProperties`, a stronger option appeared:
expose no retention setter at all and derive `retentionDays()` from the max span, which makes the
contradiction **unrepresentable** rather than merely detected.

**Done instead.** Built the derived version and amended M3's Break case, which had been written
to test the weaker guarantee. **The document was corrected to match the better implementation,
rather than the implementation being constrained to match the document** — but only because the
change was an improvement, and it was written down either way.

---

---

## Session 4 — M1 domain and persistence (2026-12-18)

### L-12 — The written schema specified three indexes where two would do

**What happened.** The architecture document called for a `UNIQUE` table constraint on
`(sensor_id, metric, recorded_at)` *plus* a separate covering index on the same three columns
with `INCLUDE (value)`. Writing the migration exposed it: a unique constraint is implemented as
an index, so the design maintained two near-identical B-trees on every insert — plus the
all-sensors index, three in total.

**Done instead.** One `CREATE UNIQUE INDEX ... INCLUDE (value)`. PostgreSQL enforces uniqueness
on the key columns while carrying `value` in the leaf, and `ON CONFLICT` infers against the key
columns regardless, so a single object does both jobs (DEC-016).

**Also corrected.** The same block specified `recorded_at DESC`. That was cargo-culted from
"latest first" intuition — these indexes serve range aggregates, and a B-tree scans in either
direction at equal cost. Dropped.

**Method note.** Neither error would have been caught by a test: three indexes work, and `DESC`
works. Only implementing the design surfaced them. Plans written before code are worth having,
but they are drafts, and the implementation is entitled to correct them.

### L-13 — A documented claim was overstated and was corrected rather than defended

**What happened.** DEC-002 justified the narrow table partly by claiming a sixth metric type
would be "a new enum constant, not an `ALTER TABLE`". Adding the `ck_reading_metric` CHECK
constraint made that false: a new metric now needs a constraint swap too.

**Done instead.** The constraint was kept — defence in depth behind the enum is worth more than
a tidy sentence — and DEC-002 was amended to say "a cheap migration" instead. The underlying
contrast with the wide model survives intact; the overclaim did not.

**Why it is logged.** The tempting move was to drop the constraint so the document stayed
correct. Letting documentation dictate engineering is backwards; correcting the document is the
cheaper and more honest repair.

### L-14 — Two break cases were invented beyond the written plan, and one found a real defect

**What happened.** The plan's M1 Break list covered concurrency, cross-metric collisions, future
timestamps and NaN. Two more were added while building, on the reasoning that *anything which
quietly alters a timestamp corrupts the dedup key*: sub-microsecond precision, and JVM timezone
sensitivity.

**Result.** The timezone case passed and turned DEC-010's assertion into evidence. The precision
case **failed**: three `Instant`s 400 ns and 600 ns apart became two rows, because `TIMESTAMPTZ`
rounds to microseconds and the rounded value is the dedup key. Harmless for weather data,
genuinely dangerous for anyone reusing the schema at high frequency. Logged as F-05 with both
the limit and the surviving resolution pinned by tests.

**Method note.** The written Break list is a floor, not a ceiling. The defect lived in a
property the plan never thought to question — that an `Instant` means the same thing after a
round trip.

### L-15 — A test that deliberately breaks the system to justify a constraint

**What happened.** `ck_reading_value_finite` looked redundant: `MetricType.accepts()` already
rejects NaN before anything reaches SQL.

**Done instead.** Kept it, and wrote a test that *drops* the constraint, inserts a NaN beside a
good reading, and asserts `avg(value)` returns NaN — then restores the constraint. The
justification for the constraint is a demonstration of what happens without it, which is far
more durable than a comment asserting that it matters.

**Why it matters here.** The failure mode is silent and retroactive: one bad row makes every
aggregate over any range containing it meaningless, and the API keeps returning 200 OK.

---

---

## Session 5 — M2 ingestion API (2026-12-18)

### L-16 — The plan's solution to partial batch failure was more complex than needed

**What the plan said.** Use a transaction per bundle, so one bad bundle in a 500-item backfill
cannot roll back the good ones. The milestone's Risk note called this out as the thing most
likely to be got wrong.

**What building it showed.** The premise was that invalid bundles would reach the database and
fail there. They need not. Validating the whole request first and writing only the survivors
gives the same guarantee with one batched statement instead of 500 transactions — and lets one
query resolve every sensor in the request, where per-bundle transactions would have implied a
lookup per bundle.

**Done instead.** Validate-then-write, recorded as DEC-018, with the plan's risk note struck
through rather than quietly dropped so the change of approach is visible.

**What it does not solve, stated plainly.** A row that passes validation but is still refused by
the database fails the entire request. That can only happen if validation and schema constraints
disagree, which is a systemic bug — failing loudly is right, and partial success would disguise
it. `MetricTypeSchemaTest` exists to keep the two in step.

### L-17 — A plausible-looking API that does not work, caught only by running it

**What happened.** Strict duplicate-key detection was wired with
`StreamReadFeature.STRICT_DUPLICATE_DETECTION` — the current Jackson constant, and exactly what
one would write from memory. The Spring context then refused to start: `Unknown feature class`.
Spring's `Jackson2ObjectMapperBuilder` maps only the older `JsonParser.Feature` family.

**Why it is worth logging.** The code compiled, read correctly, and was wrong. No amount of
review would have caught it, because the mistake is in a compatibility boundary between two
libraries rather than in the logic.

**Second-order lesson.** The failure presented as 25 identical errors whose first reported cause
named a *router bean* — JUnit's context-failure threshold had suppressed the original exception
and reported the downstream collapse instead. Diagnosing it meant re-running a single test to
get the real message. Worth knowing: when every test in a Spring class errors identically, the
reported cause is usually not the cause.

### L-18 — A failing test that was wrong about the code, not the other way round

**What happened.** After the fix, 21 of 25 tests passed and `batchStored` failed. The temptation
was to look for a bug in the batch endpoint.

**What it actually was.** The test generated bundles timestamped 10:00–19:00 against a clock
fixed at 12:00, so seven of them were genuinely in the future and the clock-skew guard correctly
rejected them. The code was right; the fixture was wrong.

**Done instead.** Fixed the fixture, and left a comment on it recording what the earlier version
did and why it failed — a note that documents a working guard is worth more than a silently
corrected literal.

**Method note.** The default assumption on a red test should not be "the code is broken". Here
the failure was, in effect, an unplanned test of the future-timestamp guard, and it passed.

---

### L-19 — The user closed a gap the AI had filed and moved on from
**Milestone:** M2a · **Date:** 2026-12-18

**Asked:** "Wrap the request input stream in a counting FilterInputStream that throws at 4 MiB,
map that to 413, and add a real-HTTP test that sends a chunked 5 MiB body with no
Content-Length."

**Returned (at M2):** The AI had written the `Content-Length` check, noticed in its own Break
step that a chunked request bypasses it, filed it as F-08 and declared it out of scope for a
PoC.

**Problem with it:** Filing the gap was right; the scoping was not. The fix is about sixty lines
and the hole is reachable by *omitting a header*. "Documented, not fixed" is a reasonable
disposition for work that is large or speculative, and a poor one for a guard that reads as
enforcement but is not. The user, not the AI, made that call.

**Done instead:** DEC-022. Counting stream, both body accessors wrapped, two layers kept for
different reasons, verified at 5 MiB and 50 MiB over a real socket.

**Decision/issue raised:** DEC-022, F-08 closed, F-10 and F-11 added.

---

### L-20 — The AI blamed its own new code for a failure its test payload caused
**Milestone:** M2a · **Date:** 2026-12-18

**Asked:** (same task) — the real-HTTP test failed on the chunked case.

**Returned:** On the first real-HTTP run the chunked request died with a broken pipe, and a
follow-up `curl` showed a **400** for *every* request, chunked or declared, small or large. The
AI concluded that the new wrapper had broken the request-body path for the whole service and
began reasoning about Tomcat's `CoyoteInputStream`, `available()` and `isReady()`.

**Problem with it:** The wrapper was fine. The test and the `curl` commands posted a bare JSON
array to `/api/v1/readings/batch`, which takes `{"readings":[...]}`. Jackson rejected the first
token, so the body was never read far enough for the byte cap to fire; the 400 was correct and
the broken pipe was its side effect. The suspicion was shaped by the fact that the wrapper was
the newest code, which is exactly the bias to resist.

**Done instead:** Stopped theorising and logged the actual exception. One line of the stack
trace — *"Cannot deserialize value of type `BatchReadingRequest` from Array value"* — ended the
investigation immediately. Payloads corrected; the wrapper was never changed.

**Method note.** Two signals had already said the wrapper was innocent and both were read the
wrong way round. All 26 MockMvc tests still passed, which the AI dismissed as "MockMvc does not
exercise the wrapper" — true, but it also means those tests exercised the *payload shape*, and
they were using the right one. And the symptom was a **declared-length** request failing, which
the counting layer never touches. A guess costs nothing to make and nothing to check; the cheap
check should come first.

**Decision/issue raised:** None. Recorded because the diagnosis was wrong before it was right,
and because the fix for a wrong diagnosis is evidence, not more reasoning.

---

### L-21 — A string-formatting bug that only an assertion on the message could catch
**Milestone:** M3 · **Date:** 2026-12-18

**Asked:** Build the query API, including actionable error messages.

**Returned:** For an unknown statistic the AI wrote

```java
"'%s' is not a statistic... Valid values are %s. The default "
        + "is %s.".formatted(raw, Statistic.validValues(), Statistic.DEFAULT)
```

**Problem with it:** `.formatted` binds to the last string literal, not to the concatenation, so
only `"is %s."` was formatted — with the *first* argument. The response read *"Valid values are
%s. The default is MEDIAN."*: two unfilled placeholders, and the caller's own invalid input
presented as the default value. It compiles, it returns 400, and reading the code does not
reveal it.

**Done instead:** Parenthesised the concatenation. The same pattern was grepped for across the
new code; `QueryRange` already had it right.

**Method note.** The test that caught it asserted the message *content*, not the status code. A
test asserting only `400` would have passed on a response telling the user their input was the
system's default. This is the argument for asserting what an error says and not merely that it
happened — the error path is the part of an API a caller reads most carefully and the part least
likely to be exercised before release.

**Decision/issue raised:** F-12.

---

### L-22 — A test that passed for the wrong reason
**Milestone:** M3 · **Date:** 2026-12-18

**Asked:** The plan's own break list: "a range spanning a DST boundary — assert UTC storage makes
this a non-event, and prove it rather than assume it."

**Returned:** The AI wrote a test querying across Ireland's October clock change and asserted the
response. It passed.

**Problem with it:** It passed because a range in October is outside the 35-day retention horizon
from a December clock, so the service refused it before any date arithmetic ran. The test
asserted a 400 and got one — from an entirely unrelated rule. It would have passed with the
timezone handling completely broken, which is precisely what the plan said not to assume.

**Done instead:** Kept the retention assertion, since it is correct and worth having, and added a
direct check of the instant arithmetic in SQL: two readings inside the repeated local hour, each
counted exactly once by a half-open UTC window.

**Method note.** "The test passes" and "the test tests the thing" are different claims. A green
test whose subject is guarded by an earlier rule proves only that the earlier rule works. Worth
checking *why* a break-step test passes, not just that it did — the plan had even flagged this
one with "prove it rather than assume it", and the first attempt still assumed it.

**Decision/issue raised:** F-16.

---

### L-23 — A second AI session reviewed the work and found what this one had closed too early
**Milestone:** M3a · **Date:** 2026-12-18

**Asked:** The user ran an independent AI review session against the repository and passed its
findings back for assessment.

**Returned:** Nine findings plus doc drift. Three were already fixed by work the reviewer saw
land mid-review. Six were real, and two were serious.

**The one that matters (F-17).** `{"TEMPERATURE":8.4,"temperature":22.1}` returned
`201 {"accepted":1,"duplicatesIgnored":1}` with 22.1 destroyed. This project had written DEC-019
about strict JSON duplicate detection, tested the raw-duplicate case, and considered the question
settled. It was not: Jackson compares raw keys and `MetricType.parse` is case-insensitive, so the
collision happened *after* the guard and `ON CONFLICT DO NOTHING` absorbed a genuine reading as a
replay. Both guards were individually correct. The gap was between them.

**Problem with this session's own work:** the Break steps had asked "does the duplicate-key guard
work?" and answered yes. The question that would have found this is "what can still collide after
everything has been normalised?" — and having just written the normalisation, this session was
the least likely reader to ask it. Reviewing your own assumptions mostly re-derives them.

**Done instead:** Reproduced every finding before changing anything, including measuring the
amplification (0.5 MB request → 3.8 MB response) rather than accepting the reviewer's number.
Fixed F-17 and F-18 with tests that fail without the fix, plus F-19 through F-23. The reviewer's
suggested fix for F-17 was "reject the collision **or** make parsing case-sensitive"; the second
option was rejected, because real firmware sends lowercase and the leniency was never the bug.

**Where the review was wrong or stale:** the failing test it opened with was this session's own
payload-shape mistake, already fixed (L-20) — it had reviewed a working tree mid-change and said
so. Its doc-drift point about the query guard being claimed before M3 was true when written and
is now simply true, M3 having landed. Its reading of F-05 and DEC-016 as strengths was fair but
is not a finding.

**Decision/issue raised:** DEC-029, DEC-030, DEC-031; F-17 through F-23.

**Method note.** The most valuable finding came from the one party that had not read this
codebase while writing it. Two of the six real defects were invisible to a status-code assertion
and one was invisible to any test that did not set a Turkish locale. That is an argument for
adversarial review by someone — or something — with no memory of why the code looks the way it
does, and it is worth saying plainly that this session's own Break discipline, which was thorough
enough to find F-12 and F-13, did not find F-17.

---

### L-24 — The user rejected the AI's own security fix by answering a question about scope
**Milestone:** M3a · **Date:** 2026-12-18

**Asked:** "auth is out of scope, yes" — confirming OI-03 in response to DEC-031.

**Returned (the AI's earlier fix):** F-19's information leak had been closed with
`management.endpoint.health.show-details: when-authorized`, which reads like the textbook answer
and was accepted without much thought.

**Problem with it:** the user's confirmation made it wrong. With authentication permanently out of
scope and no security starter on the classpath, nothing can ever be authorised, so
`when-authorized` is `never` forever. The leak was closed by deleting the diagnostics the endpoint
exists to provide — an operator facing `{"status":"DOWN"}` learns nothing about which component
failed. The AI had reached for the setting that *names* the right policy rather than the one that
*enforces* it under this project's actual constraints.

**Done instead:** DEC-032 — the whole actuator moved to its own port, details restored, and
`docker-compose.yml` publishing it with a comment saying production does not. A port is a boundary
that needs no credentials to enforce, which is exactly what is available when auth is off the
table.

**What fixing it properly then exposed:** `/actuator/prometheus` was equally public and carries
far more than health ever did. The review had flagged only health; taking the fix seriously
surfaced the larger half of the same hole, and one port move covers both plus every endpoint added
later.

**Method note.** A four-word answer about scope invalidated a fix that had already been committed
and written up. Worth noting that the first fix was not careless — it was the conventional
mitigation, applied without checking whether its precondition held in this project. The general
form: a security control that depends on a mechanism the project has explicitly declined to build
is not a control, however standard it looks in isolation.

**Decision/issue raised:** DEC-032 (supersedes the first fix for F-19), F-24.

---

<!-- Append at each milestone's Reflect step. Prefer entries where the first answer was wrong. -->

## Template

### L-NN — <one-line summary>
**Milestone:** M_ · **Date:** YYYY-MM-DD

**Asked:**
**Returned:**
**Problem with it:**
**Done instead:**
**Decision/issue raised:** DEC-__ / OI-__
