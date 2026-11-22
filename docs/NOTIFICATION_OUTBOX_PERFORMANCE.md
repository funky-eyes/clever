# Notification outbox: performance evidence before optimization

**Goal:** diagnose a sustained backlog without making the distributed publication path more complex based on hypothetical bottlenecks. Source: [NotificationOutboxDispatcher](../core/src/main/java/icu/funkye/clever/subscriptions/NotificationOutboxDispatcher.java), [JDBC notification journal](../core/src/main/java/icu/funkye/clever/persistence/jdbc).

## Do not violate the ordering contract

```text
first due-row probe
  → prepare JDBC statements
  → notification publication fence
  → outbox rows FOR UPDATE
  → journal/outbox mutation
  → COMMIT
```

**Never invert `fence → outbox lock` to `outbox lock → fence`.** Older replicas use the former order; mixed versions could deadlock. Re-read eligibility after entering the fence. Poison retry paths and the journal cursor snapshot have separate ordering rules enforced in the runtime.

## Reliable baseline signals

| Signal | Metric | Meaning |
| --- | --- | --- |
| Freshness | `clever_notification_outbox_status_last_success_unixtime_seconds`, `clever_notification_outbox_status_sample_interval_seconds` | Backlog numbers are valid only if sample is fresh |
| Real ready pressure | `clever_notification_outbox_ready`, `clever_notification_outbox_oldest_ready_age_seconds` | Excludes rows in poison/backoff; use instead of raw pending |
| Queue composition | `clever_notification_outbox_pending`, `clever_notification_outbox_deferred` | Deferred poison can inflate pending and oldest age |
| Critical section | `clever_notification_outbox_publish_fence_wait_duration_seconds`, `clever_notification_outbox_publish_fence_hold_duration_seconds` | Distinguish contention from actual fenced work |
| Fence phases | `clever_notification_outbox_publish_fence_phase_duration_seconds{phase=...}` | `prepare`, `journal_mutation`, `finalize` |
| Batch occupancy | `clever_notification_outbox_publish_fence_batch_occupancy_total{occupancy=...}` | `empty`, `singleton`, `partial`, `full` |
| Dispatch budget | `clever_notification_outbox_dispatch_runs_total{outcome=...}`, `clever_notification_outbox_dispatch_budget_exhaustions_total{composition=...}` | `drained` / `batch_budget_exhausted` / `failure` and `promoted_only` / `poison_only` / `mixed` |
| Schedule | `clever_notification_outbox_dispatch_run_duration_seconds`, `clever_notification_outbox_dispatch_schedule_lag_seconds` | Run time vs time **beyond** configured fixed delay |
| Outside fence | `clever_notification_outbox_dispatch_outside_fence_duration_seconds` | Connection/statement/probe cost, not scheduler delay |

An observation of `pending` alone is not proof of a promotion bottleneck. Ready age is based on continuous eligibility (for deferred rows, `max(created_at, next_attempt_at)`). Status gauge and timestamp are published as one snapshot; verify its age, especially after failed status polls.

## Minimal PromQL

**Fresh backlog sample** (example: latest sample within twice the configured interval):

```promql
(time() - clever_notification_outbox_status_last_success_unixtime_seconds)
<= 2 * clever_notification_outbox_status_sample_interval_seconds
```

**Mean fence wait** (substitute `hold` or `outside_fence` for other durations):

```promql
sum(rate(clever_notification_outbox_publish_fence_wait_duration_seconds_sum[5m]))
/
sum(rate(clever_notification_outbox_publish_fence_wait_duration_seconds_count[5m]))
```

**Mean fence phase duration:**

```promql
sum by (phase) (rate(clever_notification_outbox_publish_fence_phase_duration_seconds_sum[5m]))
/
sum by (phase) (rate(clever_notification_outbox_publish_fence_phase_duration_seconds_count[5m]))
```

**Empty fence ratio / budget exhaustion ratio:**

```promql
sum(rate(clever_notification_outbox_publish_fence_batch_occupancy_total{occupancy="empty"}[5m]))
/
sum(rate(clever_notification_outbox_publish_fence_batches_total[5m]))

sum(rate(clever_notification_outbox_dispatch_runs_total{outcome="batch_budget_exhausted"}[5m]))
/
sum(rate(clever_notification_outbox_dispatch_runs_total[5m]))
```

The outbox duration summaries do not publish percentiles. Existing queries using `_bucket` or `histogram_quantile` must be replaced. Fence-external residual comes from **the same attempt**: `max(0, attempt elapsed − fence wait − fence hold)`. A ratio with zero traffic is **no evidence**, not a zero performance cost.

## Optimization decision table

| Sustained evidence (fresh queue snapshot) | First investigation; defer other changes |
| --- | --- |
| Rising ready age + increasing fenced-empty and wait | Redundant competing replicas; only then evaluate ownership/single-active promoter |
| Full batches + budget exhaustion + growing ready backlog, but hold not dominant | Inspect `batchSize`, `maxBatchesPerRun` and cadence; separate `promoted_only` from poison-only budget waste |
| High fence hold + full batches + growth; low wait | Split `prepare` vs `journal_mutation` vs `finalize`. Consider JDBC insert batching **only** if mutation dominates |
| Mostly singleton fenced batches + fixed-cost saturation | Examine arrival rate/coalescing and cadence before redesign |
| High run duration or schedule lag + growing ready backlog | Differentiate slow run/status sampling vs external scheduler/CPU pauses |
| High outside-fence residual; low wait/hold | Examine connection acquisition, due-row probes and statement preparation, not the fenced mutation path |

**Intentionally deferred** absent matching evidence: speculative pre-validation/fingerprint/recheck, journal insert batching, fence redesign, distributed single-promoter lease. Do not optimize a theoretical issue before producing a representative production-like load trace.

## Correctness to preserve

- First-attempt poison rows are handled within the publication fence; poison-only retry path can avoid it. Deferral/backoff is anchored to validation failure, not an earlier slow read.
- Status sampling uses monotonic cadence and a consistent logical query timestamp; failed samples retain gauges but make them stale.
- Run time includes best-effort status sampling. Fixed-delay cadence is `previous run duration + dispatch interval + scheduler lag`. Scheduler lag does not belong to the outside-fence attempt residual.
- The cursor snapshot coordinates with the same publish fence; journal retention must never delete a row early due to millisecond timestamp rounding. Subscription max lifetime and heartbeat use monotonic duration; poll sleeps must not overrun the lifetime.
- Only an unexpired Task poll lease owner may mutate durable runtime state; stale provider versions and stale terminal notifications are rejected before affecting shared state.
- Unit/integration tests cover representative races, budget outcomes, phase accounting and retention boundaries, **not production throughput/SLO evidence**.

For full historical diagnostic queries and earlier reasoning, the previous [pre-cleanup version](https://github.com/funky-eyes/clever/blob/c0760b5c05993bbd44355d15ff6cfac60a746b94/docs/NOTIFICATION_OUTBOX_PERFORMANCE.md) remains available through Git history.
