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

<!-- Append at each milestone's Reflect step. Prefer entries where the first answer was wrong. -->

## Template

### L-NN — <one-line summary>
**Milestone:** M_ · **Date:** YYYY-MM-DD

**Asked:**
**Returned:**
**Problem with it:**
**Done instead:**
**Decision/issue raised:** DEC-__ / OI-__
