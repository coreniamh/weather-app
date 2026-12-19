# Working with AI on this

AI assistance was used throughout. These are the notes I kept on where it was wrong, since that is
the part worth recording.

**The dedup key.** My instruction was to timestamp each payload and index the sensor id and the
value. The value is wrong in a dedup key — two genuine readings routinely share one — and the
instruction omitted `metric`, which has to be in the key because one bundle yields five rows
sharing a sensor and an instant. Pushed back on, and changed to
`(sensor_id, metric, recorded_at)`.

**Retention.** My proposal — "max query date is a month, so keep five weeks" — conflated span with
recency. The brief bounds how *long* a window may be, not how far back it starts. Kept, with a
query guard added: without it a query for six months ago returns an empty set, which looks exactly
like "that sensor reported nothing".

**Where the AI was wrong on its own.** A duplicate-key guard that compared raw JSON keys while
metric parsing was case-insensitive, so two spellings of one metric collided after the guard and a
reading was silently destroyed; then the same bug again across bundles after the first fix was
declared complete. A security fix (`show-details: when-authorized`) that was the conventional
answer but meaningless here, since nothing can ever be authorised with authentication out of
scope — it closed a leak by deleting the diagnostics. Virtual threads enabled over a blocking
connection pool for a workload of about one request a second. Three Hibernate tuning properties set
on a path nothing writes through. A test asserting correct DST handling that passed because the
range was outside retention and never reached the date arithmetic at all.

**What I'd take from it.** Two useful habits came out of this. Asserting what an error *says*, not
just that it happened — a status-code assertion would have passed on a response telling the user
their own input was the system default. And checking *why* a test passes, not only that it did.

**On review.** A second AI session reviewed the repository and found the case-variant data loss,
which my own break-testing had missed after writing the guard and concluding the question was
settled. Reviewing your own assumptions mostly re-derives them. Every finding was reproduced before
anything was changed, and one recommendation was rejected: making metric parsing case-sensitive
would reject `temperature`, which real firmware sends, and the leniency was never the bug.

Later rounds found a query that refused a client's own "last 24 hours" because the millis on
`from` put the span a fraction under a day, a refusal message that stated a span equalled the
maximum and then rejected it, and health gauges reading the whole table three times a scrape.
Two of the suggested fixes were improved on rather than taken: a cached gauge snapshot would have
reintroduced the staleness the scheduler was rejected for, so each gauge was made cheap instead;
and truncating the query bounds to seconds fixed the span rule but then dropped a reading at
`.500` from a window a caller had ended at `.600`, so the rounding was moved into the span check
and the window itself left exactly as asked.

**Findings not acted on, and why.**

- *Rewriting pushed history* to remove a throwaway debug test that a review session committed and
  a later commit deleted. It is absent from the tip and harmless in history; a force push to a
  submitted repository risks more than the blemish costs.
- *413 before 400 on an oversized batch carrying an invalid bundle.* Bean validation runs before
  the size check, so the response names the validation failure rather than the cap. Both are
  correct refusals and the client's next action is identical; reordering means hand-rolling
  validation around the cap.
- *The unreachable `cardinality` guard for metrics.* `resolveMetrics` returns every metric when
  none is asked for, so that branch cannot be taken. It is left in place because the sensor guard
  beside it is reachable and the pair reads as one rule. Both forms are measured in the scale run,
  so the claim that it costs nothing rests on a number rather than on reading the SQL.
- *OpenAPI.* One dependency would publish a browsable page, but the README already documents every
  endpoint with runnable `curl` and the generated page would mostly restate it.
- *A distinct `NEVER_REPORTED` status* so a cold fleet does not read as 500 sensors down. Real,
  and the alert rule's `for:` duration is where production solves it; written down rather than
  built.
