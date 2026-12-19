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
