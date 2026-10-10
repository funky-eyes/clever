# Notification Outbox Performance Evidence Gate

This document defines the evidence required before changing the notification outbox promotion architecture or its
publication critical section.

The current implementation deliberately preserves the database lock order:

```text
first due-row probe
    -> prepare JDBC statements
    -> notification publish fence
    -> outbox rows FOR UPDATE
    -> validation / journal mutation / outbox mutation
    -> COMMIT
```

Do not reverse this to `outbox lock -> publish fence`. Older replicas use `fence -> outbox`; reversing the order
would introduce a rolling-upgrade deadlock surface.

## Evidence surface

Backlog health:

- `clever_notification_outbox_pending`
- `clever_notification_outbox_deferred`
- `clever_notification_outbox_ready`
- `clever_notification_outbox_oldest_age_seconds`
- `clever_notification_outbox_oldest_ready_age_seconds`
- `clever_notification_outbox_oldest_ready_age_available`
- `clever_notification_outbox_status_sample_interval_seconds`
- `clever_notification_outbox_status_sample_failures_total`
- `clever_notification_outbox_status_sample_duration_seconds{outcome=...}`
- `clever_notification_outbox_status_last_success_unixtime_seconds`
- `clever_notification_outbox_max_dispatch_attempts`

Status-sample cadence is gated by the JVM monotonic clock. Wall-clock corrections therefore cannot pause sampling or
force an early retry; epoch wall time is used only for the logical observation timestamp carried by a successful status
snapshot.

`pending` and `oldest_age` include deferred poison rows. Use `ready` and `oldest_ready_age` for promotion
performance decisions; otherwise a single old row in retry backoff can look like a growing dispatch backlog.
`oldest_ready_age` measures continuous eligibility age: JDBC uses `max(created_at,next_attempt_at)` for each due row,
so a poison row that has existed for hours but only just finished backoff starts with a near-zero ready age instead of
instantly masquerading as an hours-old scheduler backlog. The `oldest_ready_age_available` gauge is `1` when that age
is known exactly for the latest sample.

Backlog gauges are deliberately retained across best-effort status-query failures. Before using them for a performance
decision, verify that the latest successful status sample is fresh. The backlog gauges, oldest-age evidence, and
`clever_notification_outbox_status_last_success_unixtime_seconds` are published from one immutable in-process snapshot
so one Prometheus scrape cannot combine a new freshness timestamp with backlog fields from an older sample. JDBC status
snapshots carry one logical observation timestamp captured immediately before the aggregate query executes, after
connection acquisition and statement preparation; that same timestamp classifies `ready/deferred` rows and computes
their ages. A slow status query therefore makes the evidence naturally older by its own execution time when it finally
returns, which is intentional and visible in `status_sample_duration`. Compatibility journals that do not expose an
observation timestamp fall back to successful query completion. A zero
`clever_notification_outbox_status_last_success_unixtime_seconds` means no successful sample has been recorded yet.

Dispatch attempts:

- `clever_notification_outbox_dispatch_attempts_total{outcome=...}`
- `clever_notification_outbox_dispatch_attempt_duration_seconds{outcome=...}`

Bounded outcomes are `empty`, `poison_only`, `promoted`, `mixed`, and `failure`.

Publication serialization:

- `clever_notification_outbox_dispatch_outside_fence_duration_seconds`
- `clever_notification_outbox_publish_fence_wait_duration_seconds`
- `clever_notification_outbox_publish_fence_hold_duration_seconds`
- `clever_notification_outbox_publish_fence_phase_duration_seconds{phase=...}`
- `clever_notification_outbox_publish_fence_batches_total`
- `clever_notification_outbox_publish_fence_processed_rows_total`
- `clever_notification_outbox_publish_fence_promoted_rows_total`
- `clever_notification_outbox_publish_fence_batch_occupancy_total{occupancy=...}`

Fence occupancy classes are `empty`, `singleton`, `partial`, and `full`.

Fence hold phases are deliberately bounded:

- `prepare`: acquire/scan the bounded outbox rows, validate/decode them, and durably defer any poison rows found in
  that first-attempt batch.
- `journal_mutation`: capture the shared publication timestamp, bind the prepared event values, and execute journal
  INSERTs.
- `finalize`: execute the healthy outbox DELETE batch and commit the transaction.

When JDBC phase timings are available, these three phase durations exactly cover the measured fence hold interval.
Legacy/non-JDBC journals may report fence wait/hold without phase diagnostics; absence of phase series is therefore
"unknown", not zero.

Dispatcher budget and cadence:

- `clever_notification_outbox_dispatch_batch_size`
- `clever_notification_outbox_dispatch_max_batches_per_run`
- `clever_notification_outbox_dispatch_interval_seconds`
- `clever_notification_outbox_dispatch_run_duration_seconds`
- `clever_notification_outbox_dispatch_schedule_lag_seconds`
- `clever_notification_outbox_dispatch_runs_total{outcome=...}`
- `clever_notification_outbox_dispatch_budget_exhaustions_total{composition=...}`

Run outcomes are:

- `drained`: a batch processed fewer rows than `batchSize`, so the run stopped before using its batch budget.
- `batch_budget_exhausted`: every allowed batch was full enough to continue and the run stopped only because
  `maxBatchesPerRun` was reached.
- `failure`: the run terminated exceptionally.

`batch_budget_exhausted` does **not** assert that backlog remained after the run. It only states that the dispatcher
could not prove the queue drained before consuming its configured per-run budget.

Budget-exhaustion composition is calculated across every processed row in that run:

- `promoted_only`: all rows consuming the run budget were promoted;
- `poison_only`: every row consuming the run budget was durably deferred;
- `mixed`: both promotion and poison deferral consumed the run budget.

A poison-only exhaustion is still a real budget exhaustion: a full poison batch can consume the configured run budget
and leave healthy rows for the next scheduler tick. The composition metric exists to distinguish that operational
cause from sustained healthy promotion pressure; it does not change the dispatcher continuation rule.

## PromQL diagnostics

Backlog-status sample age:

```promql
time() - clever_notification_outbox_status_last_success_unixtime_seconds
```

A practical freshness guard is to require the sample age to remain within a small multiple of the configured sampling
interval, for example:

```promql
(
  time() - clever_notification_outbox_status_last_success_unixtime_seconds
)
<=
2 * clever_notification_outbox_status_sample_interval_seconds
```

Status sampling failures:

```promql
rate(clever_notification_outbox_status_sample_failures_total[5m])
```

Status-sample p95 by outcome:

```promql
histogram_quantile(
  0.95,
  sum by (outcome, le) (
    rate(clever_notification_outbox_status_sample_duration_seconds_bucket[5m])
  )
)
```

If the freshness guard is false, treat `ready`, `deferred`, and oldest-age gauges as stale evidence rather than
current queue pressure. If status-sample latency is material relative to full dispatcher-run duration, investigate the
status query before attributing cadence pressure to promotion work.

Outside-fence p95 for attempts that actually acquired the publish fence:

```promql
histogram_quantile(
  0.95,
  sum by (le) (
    rate(clever_notification_outbox_dispatch_outside_fence_duration_seconds_bucket[5m])
  )
)
```

This metric is computed per fenced dispatch attempt from the same elapsed-time sample used for the total
dispatch-attempt histogram:

```text
outside = max(0, attempt elapsed - fence wait - fence hold)
```

The shared end boundary prevents metrics bookkeeping between two clock reads from leaking into the residual. Do not
estimate outside-fence latency by subtracting independently aggregated p95 values; histogram quantiles are not
additive.

Fence wait p95:

```promql
histogram_quantile(
  0.95,
  sum by (le) (
    rate(clever_notification_outbox_publish_fence_wait_duration_seconds_bucket[5m])
  )
)
```

The fence statement itself is prepared before the wait timer starts. This keeps driver/server-side statement-prepare
latency in the fence-external residual instead of misclassifying it as replica lock contention. The wait sample still
includes the database round trip required to execute the prepared `FOR UPDATE` and acquire the row lock, so interpret
a rise relative to the normal uncontended baseline rather than treating every non-zero sample as contention.

Fence hold p95:

```promql
histogram_quantile(
  0.95,
  sum by (le) (
    rate(clever_notification_outbox_publish_fence_hold_duration_seconds_bucket[5m])
  )
)
```

Fence phase p95 by phase:

```promql
histogram_quantile(
  0.95,
  sum by (phase, le) (
    rate(clever_notification_outbox_publish_fence_phase_duration_seconds_bucket[5m])
  )
)
```

Average fence time by phase:

```promql
sum by (phase) (
  rate(clever_notification_outbox_publish_fence_phase_duration_seconds_sum[5m])
)
/
sum by (phase) (
  rate(clever_notification_outbox_publish_fence_phase_duration_seconds_count[5m])
)
```

Fenced-empty ratio:

```promql
sum(rate(clever_notification_outbox_publish_fence_batch_occupancy_total{occupancy="empty"}[5m]))
/
sum(rate(clever_notification_outbox_publish_fence_batches_total[5m]))
```

Full-batch ratio:

```promql
sum(rate(clever_notification_outbox_publish_fence_batch_occupancy_total{occupancy="full"}[5m]))
/
sum(rate(clever_notification_outbox_publish_fence_batches_total[5m]))
```

Average rows processed per fenced batch:

```promql
sum(rate(clever_notification_outbox_publish_fence_processed_rows_total[5m]))
/
sum(rate(clever_notification_outbox_publish_fence_batches_total[5m]))
```

Dispatcher budget saturation:

```promql
sum(rate(clever_notification_outbox_dispatch_runs_total{outcome="batch_budget_exhausted"}[5m]))
/
sum(rate(clever_notification_outbox_dispatch_runs_total[5m]))
```

Budget exhaustion by run composition:

```promql
sum by (composition) (
  rate(clever_notification_outbox_dispatch_budget_exhaustions_total[5m])
)
```

Dispatcher run-duration p95:

```promql
histogram_quantile(
  0.95,
  sum by (le) (
    rate(clever_notification_outbox_dispatch_run_duration_seconds_bucket[5m])
  )
)
```

For fixed-delay scheduling, the start-to-start cadence is approximately:

```text
previous run duration
+ configured dispatch interval
+ scheduler lag
```

The scheduler uses the full configured `Duration` at nanosecond precision, matching the interval used by schedule-lag
accounting; sub-millisecond intervals are therefore not truncated to zero or silently measured against a different
configured delay.

The run-duration boundary includes dispatch work and best-effort status sampling because both complete before
`scheduleWithFixedDelay` starts its configured delay.

Dispatcher schedule-lag p95:

```promql
histogram_quantile(
  0.95,
  sum by (le) (
    rate(clever_notification_outbox_dispatch_schedule_lag_seconds_bucket[5m])
  )
)
```

This measures only delay beyond the configured fixed-delay interval between the previous fully completed
`runSafely()` invocation and the next invocation start. It does not include dispatch-attempt work, status sampling,
or the configured interval itself.

Configured per-replica scheduled row budget:

```promql
clever_notification_outbox_dispatch_batch_size
*
clever_notification_outbox_dispatch_max_batches_per_run
/
clever_notification_outbox_dispatch_interval_seconds
```

This is a configuration ceiling, not a throughput prediction. Fixed-delay scheduling, database latency, failures, poison
handling, and fence contention can all reduce actual throughput.

Promotion efficiency while fenced:

```promql
sum(rate(clever_notification_outbox_publish_fence_promoted_rows_total[5m]))
/
sum(rate(clever_notification_outbox_publish_fence_processed_rows_total[5m]))
```

Treat divisions with no traffic as no evidence rather than zero performance.

## Decision gate

Use a sustained production-like workload. Do not make an architectural decision from one scrape or one short spike.
Backlog-dependent branches below also require a fresh successful outbox-status sample; stale gauges are not evidence
that current queue pressure still exists.

### Replica contention / wasted serialization

Evidence pattern:

```text
fenced-empty ratio rises
AND fence wait rises
AND ready backlog or oldest-ready age is material
```

Interpretation:

Multiple replicas are passing the cheap due-row probe and then serializing on work that another replica consumes
before they enter the critical section. The canonical path refreshes its due-row cutoff immediately after acquiring
the publish fence, so rows that become eligible while a replica is waiting are still available to that fenced batch.
The poison-retry fast path also ends its old transaction and performs a fresh due-row probe when a locking retry read
comes back empty after a concurrent row change; a retry race with no remaining due work therefore returns empty without
touching the publish fence. A fenced-empty sample is consequently not caused merely by stale eligibility or by a
retry-poison row disappearing while another replica waits on its outbox lock.

Candidate next step:

- evaluate a single-active promoter / database lease, or another ownership mechanism.

Do **not** start with JSON, encryption, or INSERT micro-optimizations for this pattern.

### Dispatcher budget is the limiter

Evidence pattern:

```text
full-batch ratio is high
AND batch-budget-exhausted ratio is high
AND ready backlog / oldest-ready age continues to grow
AND fence hold is not the dominant latency
```

Interpret the exhaustion composition before changing the dispatcher budget:

- `promoted_only` dominates while ready backlog grows: evaluate `maxBatchesPerRun`, `batchSize`, and dispatch
  cadence before changing journal persistence semantics.
- `poison_only` dominates: investigate the invalid-row source and retry/defer pressure first. Increasing the budget
  may only spend more work repeatedly classifying bad rows. Poison retry backoff starts when validation has actually
  failed and the row is about to be durably deferred; decrypt/validation latency therefore cannot silently consume the
  configured retry delay before commit.
- `mixed` is material: quantify promotion efficiency and poison-row production before deciding whether budget or
  data-quality remediation is the first lever.

A high full-batch ratio or batch-budget-exhausted ratio alone is not evidence that JDBC insertion is the bottleneck.

### Fence critical section is the limiter

Evidence pattern:

```text
fence wait is low
AND fence hold is high
AND full-batch ratio is high
AND dispatcher budget is not the primary limiter
AND ready backlog / oldest-ready age grows
```

Interpret the phase evidence before changing the critical path:

- `prepare` dominates: investigate outbox row locking, structural validation, decrypt/reencrypt work, and poison
  deferral. Speculative pre-validation is only a candidate if validation/decode CPU is actually material.
- `journal_mutation` dominates: evaluate JDBC `executeBatch` or a dialect-safe multi-row INSERT.
- `finalize` dominates: investigate outbox DELETE batching and database COMMIT/fsync latency before changing INSERT
  behavior.

This is the gate for journal INSERT batching; high fence hold alone is not enough.

### Per-transaction fixed cost dominates

Evidence pattern:

```text
singleton occupancy dominates
AND fence hold is high
AND ready backlog grows
```

Interpretation:

The workload is paying substantial fixed transaction/fence cost for very small batches.

Candidate next step:

- investigate why rows are not accumulating into batches;
- consider dispatch cadence / coalescing before making the critical section more complex.

### Dispatcher cadence is late

Evidence pattern:

```text
ready backlog / oldest-ready age grows
AND status evidence is fresh
AND (
  dispatcher run-duration p95 is material
  OR schedule-lag p95 is material relative to the configured interval
)
```

Interpret the two cadence components separately:

- high run duration with low schedule lag: the dispatcher itself is occupying the cycle; compare
  `status_sample_duration` with dispatch-attempt/fence/phase evidence before deciding whether the time is promotion
  work or backlog-status sampling;
- low run duration with high schedule lag: investigate executor starvation, long JVM pauses, host/container CPU
  throttling, or other runtime scheduling pressure.

Do not attribute schedule lag to JDBC connection acquisition or the publish fence, because lag is measured after the
previous run completed and before the next run starts.

### Work is slow outside the publication fence

Evidence pattern:

```text
outside-fence latency is high
AND fence wait is low
AND fence hold is low
AND ready backlog / oldest-ready age is material
```

Candidate next step:

- investigate connection acquisition;
- first due-row probe;
- statement preparation;
- runtime pauses that occur while the dispatch attempt is actually executing.

The due-row eligibility cutoff is captured only after JDBC connection acquisition and transaction setup. Pool wait therefore
cannot freeze eligibility at an earlier wall-clock and turn work that became due during acquisition into a false
`empty` attempt. When such work is due once the connection is usable, the attempt proceeds normally and the preceding
connection wait remains visible in the fenced attempt's outside-fence residual.

Scheduler lateness before a run starts is intentionally excluded from outside-fence timing. Diagnose it separately
with `clever_notification_outbox_dispatch_schedule_lag_seconds`.

Do not optimize the publication critical section for this pattern.

## Deferred optimizations

The following remain intentionally deferred until their matching evidence pattern is observed:

- speculative pre-validation + fingerprint/recheck;
- journal INSERT batching / multi-row INSERT;
- publication fence redesign;
- single-active promoter / lease.

Speculative pre-validation has additional rolling-upgrade and TOCTOU complexity and is especially inappropriate
without evidence that validation CPU inside the fence is material.

## Regression evidence

The test suite contains deterministic evidence for:

- cross-replica publish-fence wait measurement;
- a real fenced-empty race after two replicas pass the due-row probe;
- fence-statement preparation that remains outside the timed acquisition path, preventing prepare latency from
  masquerading as publish-fence contention;
- due-row eligibility captured after connection/transaction setup, including a blocked-connection regression where a
  row becomes due while acquisition is stalled and must still be processed by that run;
- due-row eligibility refreshed again after publish-fence acquisition, including a blocked-fence regression where the
  originally due row disappears and another row becomes due during the wait without producing a false fenced-empty;
- poison retry backoff anchored to the actual deferral boundary on both first failure and retry fast paths, so slow
  outbox read/decrypt/validation work cannot shorten the configured 5s/10s retry delays;
- oldest-ready age based on continuous eligibility rather than original creation time, so a poison row becoming due
  after backoff cannot manufacture an old ready-backlog signal;
- retry-fast-path eligibility refreshed after the cheap retry probe and before the locking outbox read, so a healthy row
  becoming due during a slow probe forces rollback to the canonical publish-fence path instead of being hidden behind
  a stale poison-only decision;
- an empty retry locking read after a concurrent row disappearance ends the old transaction and re-probes from a fresh
  snapshot, avoiding a synthetic publish-fence acquisition/fenced-empty sample when no due work remains;
- single-replica `8 + 8 + 2` burst occupancy;
- multi-replica `8 + 8 + 1` burst behavior;
- dispatcher `drained`, `batch_budget_exhausted`, and `failure` run outcomes;
- promoted-only, poison-only, and mixed composition for runs that exhaust the configured batch budget;
- poison retry batches that bypass the global publish fence;
- first-attempt poison rows that still consume real fenced work;
- JDBC fence-phase timings whose `prepare + journal_mutation + finalize` total exactly equals fence hold;
- fenced-empty races whose journal-mutation phase is exactly zero;
- outside-fence samples that are one-for-one with fenced batches under single- and multi-replica burst load;
- ready-backlog age that excludes deferred poison rows from promotion-pressure evidence;
- status-sample freshness and failure evidence so retained backlog gauges cannot silently masquerade as current data;
- full dispatcher-run duration plus fixed-delay scheduler lag, with boundaries matching
  `scheduleWithFixedDelay` cadence semantics and remaining independent from dispatch-attempt outside-fence time;
- status-sample success/failure latency so slow backlog diagnostics can be separated from promotion-path work.

Notification journal retention uses the full configured scheduler `Duration` at nanosecond precision. Because
`published_at` is stored in epoch milliseconds, a positive fractional-millisecond retention window is rounded up to
the next millisecond when computing the delete cutoff; precision loss must never make a journal row eligible for
deletion earlier than configured. This also keeps sub-millisecond retention intervals from collapsing to a zero
fixed-delay schedule.

The subscription lifetime fence is anchored before the initial journal cursor snapshot and measured with the JVM
monotonic clock. Time spent obtaining `latestSequence()` or waiting for the response stream callback therefore consumes
the configured `subscriptionMaxLifetime` instead of silently extending the cursor's retention-protected lifetime.
The JDBC cursor snapshot also acquires the same publication fence as direct publish and outbox promotion. A publication
that acquired the fence first must commit before the cursor can advance; a publication that acquires it afterward gets
a `published_at` no earlier than the protected cursor boundary. This closes the pre-commit publication-clock gap
without a second journal-row update or other write amplification.
Cursor establishment latency is exported separately as
`clever_subscription_cursor_snapshot_duration_seconds`, with failures counted by
`clever_subscription_cursor_snapshot_failures_total`. The histogram intentionally covers connection acquisition,
publication-fence wait, the cursor query, and commit as one subscription-establishment boundary; it must not be read as
outbox-promotion fence contention.
Heartbeat cadence uses the same monotonic-duration model. Empty-journal polling sleeps for at most the smaller of the
configured poll interval and the remaining subscription lifetime, at nanosecond precision, so a long poll interval
cannot carry a stream past its retention fence and a sub-millisecond interval cannot collapse into a busy loop. Epoch
wall time remains reserved for persisted journal, Task-lease, and retry timestamps.

These tests validate metric semantics. They are not substitutes for production latency measurements.
