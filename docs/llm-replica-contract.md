# LLM routing, quotas and Chat caches across replicas

[Issue #365](https://github.com/funky-eyes/clever/issues/365) compares the public gateway in [AISIX OSS `11bf123`](https://github.com/api7/aisix/tree/11bf123f094da132ba17c600839583dfdffa925d) with [Clever `2bd1142`](https://github.com/funky-eyes/clever/tree/2bd11423859a696b58d00a6af94396db7f17487e). The [baseline in #354](https://github.com/funky-eyes/clever/issues/354) excludes plugins, commercial budgets and managed services. The [subsequent AISIX changes](https://github.com/api7/aisix/compare/11bf123f094da132ba17c600839583dfdffa925d...3061a56f4bd1bdd81d026d8065b777a2e18deec3) include routing and cache key edits. The comparisons below use the pinned revision.

**Deployment boundary.** Two Clever replicas can share eligible Chat replies through PostgreSQL or MySQL. Each gateway measures its own routing signals and enforces RPM, conditional rate limits and concurrency per process in all accounting modes. Routing a caller to a stable gateway can reduce split counting. Choosing an upstream target inside that gateway cannot provide this affinity. See the [quota operating guidance](llm-registry.md#caller-model-and-provider-quotas) and the [decision on per-instance RPM](https://github.com/funky-eyes/clever/issues/365#issuecomment-7473882053).

[LLM URL rewrites](llm-registry.md#llm-url-rewrites) use process startup configuration. Database refreshes leave the rules unchanged. Deploy the same ordered list to every replica. During a rolling restart, direct traffic to replicas with the intended rules and check each Host, path and authorization grant before switching traffic.

[Semantic session affinity](llm-registry.md#keep-a-successful-semantic-selection-for-a-session) stores the selected provider in each gateway instance. A new replica, a restart, eviction or expiration can cause a fresh routing lookup and a separate metered attempt. Send turns to the same instance if you need selection continuity. Shared Chat caching and database accounting do not replicate these choices.

## Choose a billing topology

Set `clever.llm.accounting.mode` to `memory` (default) or `database` in `clever.properties`. At startup `CLEVER_LLM_ACCOUNTING_MODE` overrides the selected file. Use one mode across the deployment.

**Upgrade from the old default.** Review both settings before deployment. A blank or unsupported effective value, including the retired `local`, fails startup. For one active gateway with asynchronous accounting, replace `local` with `memory` or remove the setting. Even if you never specified a mode, the new default applies human-delegation changes on snapshot refresh. Choose `database` for live delegation checks or shared reservations and follow the [switching procedure](#switching-modes).

| Deployment | When to choose it | Operating boundary |
| --- | --- | --- |
| Single gateway, `memory` | One process can serve peak demand and delayed revocation is acceptable. | The process reserves tokens and money locally and delivers usage asynchronously. Allow headroom for outstanding attempts. If using a journal, preserve its volume over restarts and verify replay before reopening traffic. |
| One active gateway and one warm standby, `memory` | You need a standby and can tolerate delayed revocation. | Use a load balancer and network rules to allow inference on exactly one gateway, including private endpoints. The standby can refresh its snapshots but cannot see outstanding in-process reservations. Clever has no automatic leader election or fencing. |
| One or more active gateways, `database` | You need live delegation checks or shared token balances and monetary holds. | Use one highly available writable PostgreSQL or MySQL primary. Allow for database round trips and contention on popular accounts. |

Use matching versions, migrations, policy settings, clocks, JWT signing keys, credential encryption keys and, when enabled, attribution keys on both gateways. Connect both to the same writable primary.

### Snapshot authorization in memory mode

The default `memory` mode checks human delegation in the same verified LLM snapshot as routing and model grants. This applies only to local API-token JWTs and OIDC callers mapped to those tokens on the LLM data plane. Signature and expiry checks still apply. The gateway rechecks access against the current generation before dispatch. In `database` mode, the gateway also rechecks the token, owner, membership and roles against JDBC. The LLM setting does not control management, direct A2A or [MCP authorization](CONFIGURATION.md#mcp-request-snapshots).

Allow for the [snapshot refresh window](CONFIGURATION.md#llm-accounting-and-caller-authorization). A revocation may go unseen until a replica refreshes or the snapshot expires. Normal maximum age defaults to 5 seconds (`CLEVER_SNAPSHOT_MAX_STALENESS_MS`). During a qualifying JDBC outage the default maximum age is 1 hour from the start of the last successful load. Set `CLEVER_SNAPSHOT_OUTAGE_MAX_AGE_MS=0` to disable the extension. Missing or expired snapshots stop dispatch. Previously sent requests cannot be recalled.

Before opening traffic, check refresh and revocation on each gateway behind its actual database proxy. If urgent revocation cannot wait for refresh, block access at ingress until all serving gateways observe it. Follow the [handover checks](#active-and-standby-handover) before admitting traffic on a warm standby. Keep the former active fenced. Two active processes could reserve the same remaining balance.

Startup, refresh and background billing still need JDBC. The optional encrypted journal synchronizes terminal records to disk. Shared caches, OIDC key discovery and JWKS refresh, external integrations and upstream calls can still incur I/O.

### Estimated token quota policy

The default `CLEVER_LLM_QUOTA_EXCLUDE_ESTIMATED_USAGE=false` charges available estimates against direct and conditional token limits. When exclusion is enabled, settlement of an estimated attempt releases the admission reservation or adds zero in completion mode. Each gateway maintains its own combined policy counters, even in database mode. Set it to `true` to [exclude only estimates](llm-registry.md#quota-windows-and-responses) in any mode. An estimate for one component marks the whole attempt as estimated. A separate, fully reported attempt still counts in full. One gateway's setting cannot change another gateway's current reservations. Use the same setting on all replicas. Drain traffic and account for outstanding attempts before changing the policy. A restart does not recalculate historical counters. Keep exclusion disabled unless all callers are trusted. Estimated usage on a stream closed before the provider's usage frame qualifies for the same exemption.

Local encrypted journal entries preserve the settlement decision. V1 and V2 continue to charge estimates even if replay starts with exclusion enabled. V3 and V4 record excluded estimates without and with budget tags respectively. Replaying them after disabling exclusion preserves the exemption. A deferred write still records its request, usage and financial quote. It skips a second token reservation in the database when the receipt already establishes an exemption.

1. Upgrade every journal reader, including standby and recovery instances, with the switch still off. Check that each replica can recover its own backlog before enabling exclusion.
2. Before returning to an older reader, stop admissions and drain all outstanding work with a compatible reader. Disable exclusion and confirm that every journal is empty before switching binaries. An older reader refuses a directory containing V3 or V4 before delivering any entries. An unknown format also blocks recovery. Preserve the directory and key and recover with a compatible reader.
3. Continue to follow schema and backup requirements independently. Reading a journal does not establish that a binary can use the current database schema.

### Database accounting

Before dispatch, a transaction reserves the applicable token windows and budget holds, captures the price and records the pending attempt. A refusal rolls back the transaction. Exhausted limits return HTTP 429. If Clever cannot verify admission against the primary, it returns HTTP 503 without dispatch or fallback to `memory` mode. `CLEVER_LLM_BUDGET_FAIL_MODE` controls asynchronous delivery only. Database mode rejects any nonblank `CLEVER_LLM_USAGE_JOURNAL_DIR`, `CLEVER_LLM_USAGE_JOURNAL_KEY` or `CLEVER_LLM_USAGE_JOURNAL_CAPACITY` at startup.

LLM migration 51 adds [blocking budget balances](llm-budget-balances.md) for teams, callers, providers, individual members and conditional policies. Each balance tracks the current policy version, currency and both boundaries of the budget window. Reservations update the corresponding rows in the same transaction as usage, token quotas and spend. Settlement replaces each reservation with the terminal amount calculated at the pinned price. An expired pending hold continues to count.

Allow maintenance time for index creation on large ledgers. The first successful admission for a new revision, currency, window or subject can scan the applicable ledger. Rejected requests leave a cold window cold. Subsequent checks use the balances. Migration 50's team subtotal remains available for rebuilds. A warm team admission can post a batch of 64 unposted terminal quotes to that subtotal. Its balance already includes those quotes, all remaining ones and every pending hold. A rollback discards the reservation, subtotal change and posting markers together.

Budget reports and warning thresholds still read the ledger. Treat terminal quotes as immutable. Follow the [reconciliation and recovery procedure](llm-budget-balances.md#verify-and-rebuild) before reopening traffic after a discrepancy. Drain old writers before migrating or switching accounting modes.

The transaction releases its connection and locks before inference, including streams and Realtime sessions. On completion a second transaction reconciles tokens and spend together by request ID and attempt number. Repeating settlement for the same attempt cannot charge it twice. For a daily limit of five tokens, once A settles five, B rejects the next metered attempt in that window. **Allow headroom.** Several requests can each reserve one token before any of them finishes. Their actual usage and final cost can exceed the reservations.

**Recovery.** After a timeout, process loss or uncertain commit, restore the writable primary and check each affected request ID and attempt against the ledger and provider records. Use the ledger checks in [handover](#active-and-standby-handover). A pending attempt may still be streaming. When a hold expires, its amount moves to uncertain spend and still counts against the original budget window. A later completion can settle it. Check the originating gateway before treating it as interrupted. Keep unknown usage separate from zero and include uncertain holds in reconciliation. Transient SQL settlement failures use the bounded in-memory retry queue (`CLEVER_LLM_USAGE_WRITE_QUEUE_CAPACITY`, `CLEVER_LLM_USAGE_WRITE_MAX_RETRIES`, `CLEVER_LLM_USAGE_WRITE_RETRY_INTERVAL_MS`). If retries are exhausted or the queue fills, the attempt remains pending. Investigate the outstanding record before reopening affected traffic. Never repeat inference to repair a charge.

### Switching modes

1. Block new inference on all replicas. Drain requests, streams and Realtime sessions with the old workers still running. Wait for delivery retries and replay any outstanding journals using the original workers, volumes and keys.
2. Reconcile the last attempts, holds and spend on the primary. Local token counters live in memory. Plan the change at a quota reset or account for the remaining allowance separately.
3. Stop the old writers. Remove the journal settings before enabling `database`. Start every replica in the same mode, check readiness and verify admission and settlement on a dedicated team before restoring traffic. Follow the same drain and reconciliation steps for rollback.

### Memory accounting

[Phase-one billing](https://github.com/funky-eyes/clever/issues/418) in `memory` mode uses a verified snapshot and per-process monetary reservations. Terminal events reach the ledger asynchronously. A warm peer incorporates changed monetary totals on the next successful refresh that reads those commits. A balance update alone does not invalidate an unchanged routing policy. Requests already admitted can complete, and a final charge can exceed its hold.

For durable replay, give each gateway an exclusive persistent [usage journal](llm-registry.md#billing-delivery-and-local-replay) and keep its own journal key available for recovery. A standby never reads another running process's journal.

Monetary budgets and [#365 token quotas](https://github.com/funky-eyes/clever/issues/365) have different propagation rules. A settled charge can stop later admissions on a warm peer. RPM, TPM, daily tokens and concurrent requests still use per-process counters. Caller affinity can reduce split counting. It cannot coordinate different callers sharing a budget. Neither the billing failure mode `sticky` nor a sticky upstream routing strategy selects a gateway leader.

Scoped budget refresh groups caller and provider totals by team, scope, currency and window boundaries. More distinct periods and timezones can produce more groups. Volume of matching ledger rows, distinct subjects, database capacity, refresh cadence, journal sync latency and delivery backlog still affect throughput. Measure peak load and recovery time with your own policy mix. A configured refresh interval alone gives no bound on commit-to-admission delay during failure.

### PostgreSQL accounting benchmark

[The benchmark](../core/src/test/java/icu/funkye/clever/llm/LlmAccountingBenchmark.java) ran two stores with independent JDBC pools in one GraalVM 25 JVM against one PostgreSQL database. Eight closed-loop workers shared one team budget and model quota or each used a separate team and model. Each case warmed up with 128 requests, then measured 1,024 synthetic Chat attempts on fresh accounts (three input and two output tokens each). This single run covers accounting only. It excludes HTTP, inference, streaming and inter-pod networking.

The table preserves the original benchmark labels. `local` identifies the former asynchronous strategy. These measurements predate the switch to snapshot delegation and do not measure the new default’s HTTP latency.

| Mode | Teams | Admission P50/P95/P99 (µs) | Completion P50/P95/P99 (µs) | Foreground req/s | Drained req/s | Mean lock waiters |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| `local` | 8 | 48.1/96.6/3458.8 | 35.3/78.2/9757.1 | 14453.8 | 268.8 | 4.750 |
| `database` | 8 | 10175.0/16629.9/42022.8 | 6961.7/11028.9/27532.5 | 411.6 | 410.9 | 0.002 |
| `local` | 1 | 9.5/26.0/80.3 | 6.2/22.6/47.5 | 53153.8 | 214.8 | 6.469 |
| `database` | 1 | 21909.2/66245.7/99275.2 | 26002.1/73079.0/108637.5 | 131.2 | 131.2 | 6.561 |

Local completion acknowledges enqueueing. Database completion waits for commit. Foreground throughput ends at the last worker return. Drained throughput includes queued writes. The large local burst rate reflects buffering. With a shared team, database throughput fell from 410.9 to 131.2 drained requests/s. Lock waiters count benchmark sessions waiting on PostgreSQL locks, averaged over `pg_stat_activity` samples taken through drain with a 5 ms pause between queries.

Each case reconciled 1,024 successful attempts, 5,120 tokens in both usage and daily quotas, and USD 0.005120 in estimated spend. Errors, pending attempts, outstanding holds and uncertain spend were all zero.

To reproduce, set `CLEVER_TEST_POSTGRES_URL`, `CLEVER_TEST_POSTGRES_USER` and `CLEVER_TEST_POSTGRES_PASSWORD` for a disposable PostgreSQL database. The test runs migrations and writes fixture data. Run from the repository root on GraalVM 25.

```sh
mvn -pl core -am -Dskip.installnodenpm=true -Dskip.npm=true \
  -Dsurefire.failIfNoSpecifiedTests=false -Dtest=LlmAccountingBenchmark \
  '-DargLine=-Xmx1300m -XX:+UseG1GC' test
```

#### Contention and team budget aggregation

Use `-Daccounting.workers=N` (1–64, default 8) and `-Daccounting.requests=M` (default 1,024, divisible by N). The benchmark sizes each pool for its workers plus a monitoring connection. Budget for both pools on the PostgreSQL primary.

A follow-up on PostgreSQL 14.18 and GraalVM 25.0.4 used a four-vCPU host with the same workload and a fresh database per version. The original team budget query joined every charge to its usage row. The revised query reads the team, currency, admission time and amounts directly from `clever_llm_spend`. Scoped queries still join usage for attribution.

| Database mode, eight workers | Drained req/s before → after | Admission P99 (ms) | Completion P99 (ms) |
| --- | ---: | ---: | ---: |
| Eight teams | 461.5 → 471.0 | 32.2 → 29.7 | 28.2 → 28.9 |
| One team and model | 136.9 → 172.4 | 102.0 → 63.6 | 101.8 → 73.2 |

All cases reconciled. In the shared case, the mean number of sessions waiting for locks remained near 6.6. During a separate concurrency sweep, sampled lock waits were concentrated on locking reads and reconciliation updates of `clever_llm_quota`. Increasing concurrency on a single model can increase tail latency without increasing throughput.

To isolate history size, a separate SQL comparison used one team and currency with matching usage and settled spend rows in one window. After `ANALYZE` and a warm-up plan for each query, five alternating measurements gave median times of 84.2 → 29.5 ms for 100,000 charges and 782.7 → 265.5 ms for 1,000,000. Both queries returned identical totals. The revised query still scans matching charges. These single-host measurements exclude model inference and network traffic between replicas.

#### Separate caller budgets and model quotas

On PostgreSQL, [spend reservation and settlement](../core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmSpendStore.java) both take a shared lock on the team row. Publishing a budget or changing its selectors still requires the exclusive lock. This also protects the first policy publication. At READ COMMITTED, the next statement sees a policy committed while accounting waited. After locking the budget rows, the transaction reads charges in a separate statement so it sees holds and settlements committed by a previous lock holder.

- An active team budget serializes accounting on its own row. Otherwise, if any conditional budget is active, every caller locks the same first active policy in ID order, even when that policy applies to only some requests.
- In the remaining case, the transaction locks matching caller and provider budgets plus all active member budgets in scope and key order. This includes warning thresholds. A member policy serializes team accounting even though each member has a separate balance.
- Callers with independent budgets and model quotas can now proceed together within one team. A shared quota can still serialize requests before they reach spend reservation. The extra one to three locking queries per transaction can increase latency when contention is low. MySQL and H2 retain the exclusive team lock.

These measurements isolate the PostgreSQL team lock change before migration 51. The current deferred writer takes the exclusive team lock and invalidates the team's balances. Drain the old fleet before handing admission responsibility to the upgraded gateways.

##### Earlier measurements with an exclusive team lock

The following measurements predate the PostgreSQL change. Each admission and settlement took the same exclusive team lock even with separate caller budgets and model quotas. When workers shared a model quota, sampled waits concentrated on quota SQL earlier in the transaction.

For [#429](https://github.com/funky-eyes/clever/issues/429), a separate k3s trial used the database-mode admission and completion calls from the [accounting benchmark](../core/src/test/java/icu/funkye/clever/llm/LlmAccountingBenchmark.java). The trial varied caller and model sharing independently. The benchmark's built-in team sweep does not select these layouts.

| Eight workers | Drained requests/s | Admission P99 (ms) | Settlement P99 (ms) | Waiting on team SQL | Waiting on quota SQL |
| --- | ---: | ---: | ---: | ---: | ---: |
| Shared caller budget and model quota | 187.0 | 118.9 | 77.8 | 0.00 | 6.44 |
| Shared caller budget, distinct model quotas | 43.1 | 300.6 | 260.2 | 6.64 | 0.00 |
| Separate caller budgets, shared model quota | 129.4 | 95.3 | 110.6 | 0.00 | 6.28 |
| Separate caller budgets and model quotas in one team | 155.1 | 55.6 | 48.9 | 6.43 | 0.00 |
| Separate teams, caller budgets and model quotas | 355.2 | 72.6 | 66.4 | 0.00 | 0.00 |

Each value is the median of three per-process summaries. Waiting columns give the mean number of sessions sampled in a lock wait while executing SQL that referenced the named table. Sampling used `pg_stat_activity` with a 5 ms pause between queries. This identifies the waiting statement, without identifying the blocker. Do not rank configurations by these short runs. For example, the shared caller budget with distinct models ranged from 42.3 to 261.9 requests/s at eight workers.

To repeat the comparison, use three fresh PostgreSQL 16.16 databases, one per GraalVM 25 process. Use two JDBC pools of 34 connections, alternate workers between them and run one warm-up of 256 requests at eight workers. Randomize the five layouts across 1, 4, 8, 16, 32 and 64 workers. Give each group fresh identities, daily blocking caller budgets and metered model quotas. Run 384 closed-loop requests per group with three input and two output tokens at USD 1 per million tokens each. Check settled usage and spend by team, spend by caller and daily quota consumption by model. All 34,560 measured requests and 172,800 tokens reconciled with zero outstanding or uncertain holds. PostgreSQL had one CPU and 720 MiB. Each JVM had three CPUs and a 1,300 MiB G1 heap limit. The trial excluded inference, HTTP and authentication.

#### Cost of aggregating an active budget window

For PostgreSQL caller reports and cold backfills, [the window probe](../core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmSpendStore.java) checks for a 2,049th spend row for the team and currency in the half-open budget window. This adds a query to each caller aggregate. It can stop after 2,049 matches, but the database may inspect more rows to find them. Warm admission skips both the probe and the aggregate.

- For up to 2,048 matches the sum reads spend and looks up the caller by usage primary key (request ID and attempt number). A plan prepared against a tiny ledger cannot rescan that spend range for each matching usage row.
- For larger windows the sum uses the original join. This lets PostgreSQL start from a sparse caller or choose a hash join. A generic plan or outdated statistics can still make the join expensive.

The threshold is a query selection heuristic tested with 2,048 requests per team. Both queries sum the full window, including qualifying rows committed between the probe and the sum under READ COMMITTED. Check admission latency and plans with representative history and caller shares.

An earlier SQL probe used the team sum and the large-window caller join with one matching team, caller, currency and window. The [team sum](../core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmSpendStore.java#L45-L60) reads spend alone. The caller sum joins usage on request ID and attempt. Both processed the full matching history.

| Query and PostgreSQL plan | 100,000 charges (ms) | 1,000,000 charges (ms) |
| --- | ---: | ---: |
| Team, custom sequential scan | 67 | 585 |
| Team, generic index scan | 70 | 801 |
| Caller, custom hash join | 181 | 2,885 |
| Caller, generic nested loop | 1,641 | 20,002 |

The caller query switched from a hash join to a nested loop during repeated prepared executions with automatic plan selection. To isolate that choice, a second pass alternated `force_custom_plan` and `force_generic_plan` in the measurement session. At one million charges the nested loop looked up a usage row per charge. Median shared buffer hits plus reads reached 4,022,018 compared with 39,655 for the hash join. These counts include repeated visits to the same page.

The SQL probe used the migrated PostgreSQL 16.16 tables and indexes on a separate node with one CPU, 850 MiB, 128 MiB shared buffers and 4 MiB work memory. Each settled row contributed USD 0.000005. Both queries returned USD 0.50 and USD 5.00 for the two sizes, with no holds. After `ANALYZE` and a warm-up, each cell reports the median of three `EXPLAIN (ANALYZE, BUFFERS, TIMING OFF)` executions. These isolated query times exclude the rest of admission. Selectivity, the JDBC preparation lifecycle and database resources affect plan choice. Neither plan bounds the work per caller as the active ledger grows.

#### What a balance row changes

[Issue #429](https://github.com/funky-eyes/clever/issues/429) asks whether a fixed set of limits can be checked without summing the active ledger on each admission. The following three isolated experiments predate the [production balances](llm-budget-balances.md) introduced by migration 51. None changed the deployed schema or lock order.

The first experiment kept the team lock and compared the team sum above with a conditional update of a prefilled balance. The key was team, policy revision, currency and both window boundaries. One active USD window and 2,048 historical windows were present. The update added a USD 1 reservation only if the estimated spend plus all reservations including the new one stayed within USD 10. The runner checked the reservation then rolled the transaction back. It alternated statement order across seven pairs per size on PostgreSQL 16.16 with one CPU, 850 MiB and 128 MiB shared buffers.

| Matching charges | Rebuilt estimate | Median team sum (ms) | Median update (ms) | Balance rows visited per update |
| ---: | ---: | ---: | ---: | ---: |
| 100,000 | USD 0.50 | 65.743 | 0.087 | 1 |
| 1,000,000 | USD 5.00 | 734.515 | 0.150 | 1 |

Every update used an index scan and recorded five shared buffer visits. The sum processed the matching history with sequential or index scans. These are statement times from `EXPLAIN (ANALYZE, BUFFERS, TIMING OFF)` after taking the team lock. They exclude the cost of acquiring the lock, creating usage and spend rows, committing, settling and rebuilding. The largest update took 5.569 ms. A one-row lookup gives no latency guarantee.

The fixture kept expired pending and uncertain holds charged. Only the first transition from pending could replace a hold with an estimate or release it on refund. The admission timestamp selected the original window. Rebuilding under the team lock replaced the totals from spend history. The PostgreSQL probe detected injected drift, rolled back a rebuild, verified the previous state survived and repeated the rebuild successfully.

A separate two-pool JDBC fixture used team and caller balances alongside the migrated usage and spend tables. On each of PostgreSQL, MySQL and H2, 24 races for a final unit each admitted one writer. Only one of each pair of concurrent refund attempts released the hold. Two caller denials per engine rolled back the team reservation. These runs used fixed pricing and a single writer protocol. They leave policy edits, pricing changes, overlapping scopes, mixed writer versions, live backfill, threshold notifications and process failure during recovery open.

#### Caller balance and model quota under concurrency

The third experiment kept [the JDBC admission and settlement path](../core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmSpendStore.java) and the existing team and model locks. An experimental build replaced just the blocking caller sum with an update to a prefilled row keyed by team, caller, policy version, currency and the UTC day boundaries. Admission checked the cap while adding the hold. A successful settlement removed it and added the estimate in the same transaction as the spend write. The variant supported only the fixed, priced success case with no alerts. The results below do not cover large existing caller histories.

Across two matched pairs, the balance variant completed more requests per second in both runs for 29 of 30 configurations. Admission P99 improved in both runs for 24 configurations, settlement P99 for 19. At 64 workers with separate teams, mean settlement P99 rose from 328.8 to 358.3 ms. With a shared model and distinct caller budgets, the variant still averaged 50.29 sessions waiting on quota statements at 64 workers. Reducing the work per budget check leaves serialization at hot rows.

<details>
<summary>All 30 configurations, current implementation / experimental balance</summary>

Each side of a slash is the mean of two per-process results. Percentiles are per group, then averaged across processes. Wait columns show mean sampled sessions waiting on locks in statements referencing the team or quota table. They do not identify the blocking transaction. The first four layouts share a team. “Caller” refers to a caller budget and “model” to a model quota.

| Configuration | Workers | Requests/s | Admission P50 · P95 · P99 (ms) | Settlement P50 · P95 · P99 (ms) | Team waits | Quota waits |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Both shared | 1 | 203.0 / 279.6 | 3.0 · 4.4 · 7.7 / 1.8 · 2.9 · 3.9 | 1.6 · 2.5 · 4.1 / 1.5 · 2.3 · 3.2 | 0.00 / 0.00 | 0.00 / 0.00 |
| Both shared | 4 | 142.2 / 265.7 | 17.7 · 45.0 · 66.3 / 7.0 · 12.7 · 22.4 | 12.1 · 41.7 · 62.7 / 6.7 · 12.9 · 21.5 | 0.00 / 0.00 | 2.70 / 2.61 |
| Both shared | 8 | 119.5 / 260.4 | 26.7 · 92.9 · 183.3 / 10.7 · 36.0 · 50.9 | 30.1 · 109.1 · 171.6 / 11.0 · 38.2 · 48.1 | 0.00 / 0.00 | 6.44 / 6.18 |
| Both shared | 16 | 126.9 / 214.7 | 44.2 · 172.5 · 332.3 / 22.2 · 108.4 · 158.7 | 60.2 · 218.8 · 246.3 / 24.3 · 99.5 · 148.6 | 0.00 / 0.00 | 12.91 / 13.45 |
| Both shared | 32 | 143.5 / 191.0 | 66.6 · 281.3 · 416.3 / 51.4 · 221.4 · 301.9 | 80.9 · 292.2 · 388.6 / 48.1 · 236.9 · 324.9 | 0.00 / 0.00 | 26.48 / 25.50 |
| Both shared | 64 | 129.2 / 154.0 | 162.2 · 659.1 · 928.0 / 129.8 · 581.0 · 857.8 | 154.0 · 612.0 · 910.4 / 112.0 · 488.7 · 779.5 | 0.00 / 0.00 | 46.12 / 46.41 |
| Caller shared | 1 | 151.4 / 224.1 | 4.8 · 10.5 · 14.7 / 2.1 · 3.3 · 6.7 | 1.6 · 2.4 · 3.7 / 1.7 · 2.7 · 4.5 | 0.00 / 0.00 | 0.00 / 0.00 |
| Caller shared | 4 | 174.1 / 295.4 | 15.5 · 57.2 · 79.6 / 6.3 · 11.7 · 16.2 | 11.4 · 36.6 · 55.7 / 6.0 · 11.6 · 22.1 | 2.56 / 2.24 | 0.00 / 0.00 |
| Caller shared | 8 | 159.2 / 301.7 | 31.0 · 80.0 · 109.3 / 13.0 · 18.7 · 23.1 | 26.6 · 68.4 · 98.0 / 13.0 · 17.8 · 22.7 | 6.47 / 6.13 | 0.00 / 0.00 |
| Caller shared | 16 | 138.0 / 246.2 | 69.4 · 141.4 · 168.0 / 29.6 · 50.1 · 70.6 | 61.3 · 133.8 · 157.2 / 30.3 · 50.1 · 63.1 | 13.90 / 13.76 | 0.00 / 0.01 |
| Caller shared | 32 | 158.5 / 287.6 | 101.7 · 182.4 · 205.9 / 53.6 · 78.8 · 82.5 | 94.2 · 181.3 · 201.4 / 53.9 · 70.5 · 79.8 | 29.14 / 28.69 | 0.01 / 0.03 |
| Caller shared | 64 | 196.3 / 314.4 | 154.1 · 237.3 · 247.8 / 100.5 · 122.2 · 132.3 | 154.6 · 249.4 · 259.5 / 99.5 · 121.3 · 122.8 | 58.64 / 56.76 | 0.03 / 0.02 |
| Model shared | 1 | 154.7 / 218.8 | 5.2 · 11.1 · 14.1 / 2.3 · 4.4 · 8.5 | 1.7 · 2.8 · 4.6 / 1.8 · 3.1 · 5.6 | 0.00 / 0.00 | 0.00 / 0.00 |
| Model shared | 4 | 174.0 / 243.5 | 12.0 · 24.9 · 42.7 / 7.3 · 14.6 · 23.9 | 10.2 · 19.7 · 25.5 / 7.2 · 14.3 · 20.0 | 0.00 / 0.00 | 2.67 / 2.58 |
| Model shared | 8 | 182.4 / 238.1 | 15.9 · 51.9 · 67.3 / 11.4 · 41.0 · 53.2 | 16.7 · 52.1 · 66.4 / 12.2 · 40.7 · 58.7 | 0.00 / 0.00 | 6.25 / 6.20 |
| Model shared | 16 | 168.9 / 238.1 | 29.5 · 118.2 · 183.3 / 18.5 · 83.4 · 135.1 | 32.0 · 135.5 · 187.6 / 23.0 · 110.6 · 144.5 | 0.00 / 0.00 | 13.34 / 13.20 |
| Model shared | 32 | 165.5 / 199.4 | 57.0 · 239.5 · 353.4 / 44.5 · 243.6 · 341.4 | 69.1 · 254.6 · 381.7 / 51.0 · 224.6 · 280.0 | 0.00 / 0.00 | 27.18 / 26.17 |
| Model shared | 64 | 98.6 / 118.3 | 219.2 · 1013.4 · 1313.7 / 186.7 · 815.6 · 1054.4 | 191.5 · 810.2 · 1189.5 / 167.6 · 742.5 · 1088.7 | 0.00 / 0.00 | 48.77 / 50.29 |
| Neither shared | 1 | 153.6 / 253.7 | 5.0 · 10.2 · 11.8 / 2.0 · 2.9 · 3.7 | 1.6 · 2.3 · 5.9 / 1.6 · 2.4 · 4.2 | 0.00 / 0.00 | 0.00 / 0.00 |
| Neither shared | 4 | 213.5 / 299.0 | 10.2 · 21.0 · 28.3 / 6.2 · 12.0 · 24.2 | 7.9 · 16.9 · 30.6 / 6.0 · 10.3 · 22.8 | 2.50 / 2.38 | 0.00 / 0.00 |
| Neither shared | 8 | 220.2 / 280.3 | 17.3 · 28.8 · 63.1 / 14.5 · 22.3 · 25.3 | 16.2 · 23.9 · 55.2 / 14.1 · 20.5 · 22.1 | 6.27 / 6.18 | 0.00 / 0.00 |
| Neither shared | 16 | 214.4 / 277.9 | 38.6 · 49.5 · 57.1 / 27.7 · 44.5 · 54.4 | 35.5 · 46.9 · 53.5 / 27.0 · 44.6 · 50.9 | 14.05 / 13.84 | 0.00 / 0.01 |
| Neither shared | 32 | 238.7 / 274.7 | 66.1 · 94.3 · 105.9 / 54.6 · 89.2 · 108.4 | 65.1 · 89.1 · 103.0 / 54.5 · 86.2 · 98.4 | 29.04 / 28.84 | 0.03 / 0.02 |
| Neither shared | 64 | 169.6 / 215.4 | 169.5 · 303.6 · 320.0 / 138.7 · 224.3 · 257.0 | 172.4 · 311.6 · 320.3 / 138.7 · 195.0 · 198.6 | 58.27 / 56.59 | 0.01 / 0.02 |
| Separate teams | 1 | 137.6 / 280.0 | 5.3 · 11.4 · 13.8 / 1.7 · 2.7 · 5.4 | 1.6 · 2.6 · 6.0 / 1.4 · 2.3 · 3.0 | 0.00 / 0.00 | 0.00 / 0.00 |
| Separate teams | 4 | 253.3 / 382.3 | 5.1 · 51.4 · 59.4 / 3.2 · 30.4 · 43.4 | 2.5 · 26.0 · 55.1 / 2.6 · 18.1 · 42.8 | 0.00 / 0.00 | 0.00 / 0.00 |
| Separate teams | 8 | 346.6 / 379.8 | 6.2 · 58.1 · 87.7 / 5.2 · 56.1 · 63.3 | 4.0 · 56.6 · 81.6 / 4.1 · 52.2 · 58.5 | 0.00 / 0.00 | 0.00 / 0.00 |
| Separate teams | 16 | 302.6 / 364.5 | 13.8 · 82.6 · 92.2 / 11.0 · 72.5 · 77.9 | 7.9 · 74.4 · 85.2 / 8.9 · 69.0 · 72.5 | 0.00 / 0.00 | 0.00 / 0.00 |
| Separate teams | 32 | 290.5 / 331.2 | 73.4 · 111.9 · 177.0 / 33.7 · 93.1 · 102.5 | 16.7 · 87.6 · 95.9 / 40.4 · 86.6 · 91.7 | 0.00 / 0.00 | 0.00 / 0.00 |
| Separate teams | 64 | 181.4 / 187.1 | 160.5 · 764.7 · 863.5 / 134.8 · 674.0 · 732.3 | 96.9 · 246.1 · 328.8 / 104.3 · 271.9 · 358.3 | 0.00 / 0.00 | 0.00 / 0.01 |

Each of four GraalVM 25 processes used a separate fresh PostgreSQL 16.16 database, two pools of 34 connections and the CPU and memory limits described above for the caller test. The order was current, experimental, experimental, current. Each pair shared a shuffled order of the 30 groups with fresh identities per group. Each process warmed up on 256 requests with eight workers and both limits shared. Each group then issued 256 closed-loop requests through alternating pools by worker. Prices were USD 1 per million input or output tokens. Each successful request reported three input and two output tokens. The test measured elapsed time through the last completed settlement, sampled lock waits with a 5 ms pause and checked durable totals after each group.

All 30,720 measured requests and 153,600 tokens reconciled with the team and caller spend totals and model quotas. Both variants had zero errors, pending requests and outstanding or uncertain holds. The experimental balances also matched the ledger. Two pairs and short groups leave order effects and host load as possible influences. This is a JDBC comparison with no gateway HTTP, authentication or inference. The two-replica investigation in [#438](https://github.com/funky-eyes/clever/issues/438) needs its own measurements.

</details>

### Rebuilding balances with older writers

A writer that only updates the ledger can invalidate materialized balances **even when it takes the team lock**. Before using a balance for admission, fence every writer, including pending settlements and background recovery. Keep the ledger authoritative while any writer can still bypass the new protocol.

For [#429](https://github.com/funky-eyes/clever/issues/429), an isolated GraalVM 25 experiment used two independent pools per database on H2, PostgreSQL and MySQL. It ran the production migrations and added two experimental tables for the writer generation and three balances. The fixture covered one team, two callers, one policy revision and one USD day. Under the [team lock](../core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmSpendStore.java), the candidate checked the expected generation and ledger rows, replaced each balance with its aggregate, verified all three and advanced the generation in the same transaction.

| Check | Result on each database unless stated otherwise |
| --- | --- |
| Backfill | An unrecognized caller, an unknown quote state and a missing estimate each stopped publication. After fixture repair, the team had USD 0.25 estimated and USD 2 reserved. The expired pending and uncertain holds each counted once. The refunded row, next day and other currency contributed zero. |
| Interruption | An explicit rollback left the previous values visible. On PostgreSQL and MySQL, a separate JVM also halted after the first rewrite before commit, then another halted immediately after commit. A peer saw all old or all new values respectively. A stale rebuild and a cooperating writer that had read the old generation were refused. |
| Price change | Two late estimates for 250,000 input tokens used the rates stored at admission. Versions 7 and 8 charged USD 0.25 and USD 0.50 respectively. Replays changed neither balance. |
| Writer unaware of the generation | A synthetic ledger-only reservation left the team and one caller short by one hold. Rebuilding restored the team to USD 1 estimated and USD 2 reserved. The pre-migration [JDBC usage store](../core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmUsageStore.java) then settled that attempt and rejected its duplicate. The same two balances were stale again. Two successive rebuilds both returned USD 1.50 estimated and USD 1 reserved for the team. |

The prototype used synthetic spend rows and controlled writes. Only the last settlement and its replay went through the then-current usage store. The experiment predates migrations 50 and 51. Before a rollout, verify every scope and budget window, changes to policies and billing modes, writer exclusion across replicas, database recovery and the time that backfill blocks traffic. The process exits above test client loss with a running database.

## Active and standby handover

For a planned change from gateway A to gateway B, keep the database primary unchanged. To test the standby's budget view during a drill, first use a dedicated team with a loopback provider and caching disabled. Spend that team's remaining budget through A, then include its final request in the checks below.

1. **Fence A first.** Remove A from every public inference route, including direct and alternate ingress paths. Keep B out of public rotation. Stop automatic failover rules from reopening A. Retain private management and database access for verification and replay.
2. **Drain A.** Let admitted requests, streams and WebSocket tasks finish. Confirm that clients using existing connections cannot submit more work. Track the final request IDs and attempt ordinals, including retries. Leave the accounting workers running.
3. **Verify the ledger.** Reconcile the final requests against `GET /teams/{team}/llm/usage/attempts?request_id={id}`, `GET /teams/{team}/llm/spend` and the applicable budget reports. Check terminal outcomes, outstanding holds, write failures and unacknowledged journal entries. Investigate missing or pending records. A clean shutdown or a client response alone cannot prove settlement.
4. **Verify B's local view.** Wait for a successful snapshot refresh on B after the last commit. A management read can see the database before B uses that balance for admission. Use the private test path on B to confirm that the exhausted team gets HTTP 429 `budget_exceeded` without an upstream call. A quota rejection or HTTP 503 is inconclusive. Keep customer traffic closed if catch-up is uncertain.
5. **Open B only.** Verify the load balancer and direct paths, then monitor new settlements and write failures. Keep A fenced when it returns. To fail back, repeat the same steps with A and B reversed, including draining B and checking A's refreshed balance.

**Unplanned loss.** Isolate the old active even if it appears unreachable. If its volume survives, recover it with a single isolated process using the original path, key, database URL and dialect. Let it replay into the same database before the ledger and standby checks. Never resubmit inference to reconstruct accounting. If the disk or key is lost, entries that reached only that disk cannot be recovered by B. A crash before terminal recording or a dropped in-memory write can leave a gap even with an intact database. Reconcile against provider records and keep affected traffic closed if the remaining budget cannot be established. Reopening earlier accepts an explicit risk of missing charges and overspend.

## Target selection and attempts

| Capability | AISIX OSS | Clever behavior and evidence |
| --- | --- | --- |
| Priority and fallback | [Higher tiers first][a-select]. Failover follows configuration order within a tier. Weighted round robin rotates the starting point. | [Clever orders each tier][c-select] with a replica-local smooth weighted schedule. Failover preserves the configured order within a tier. [All six strategies](../core/src/test/java/icu/funkye/clever/llm/LlmMetricTargetSelectionTest.java) give priority precedence among eligible targets. The [two-process probe][routing] checks ordering, changed weights and fallback with JSON and SSE. |
| Sticky target | [Ketama and an ordered key chain][a-hash] support named headers, cookies, API key IDs and client IPs. | By default, [weighted rendezvous][c-hash] uses caller ID and `X-Clever-Session-ID`. Without a session it uses weighted round robin. The [probe][routing] compares 32 keys on two replicas. Custom [hash sources](llm-registry.md) try named headers, cookies, authenticated key ID and resolved IP in configured order. A missing custom key hashes as an empty string. Target placement differs from Ketama. |
| Cost, latency and load | [The ranking functions][a-score] sum input and output unit prices, rank missing prices last, probe unmeasured targets first for latency and divide in-flight work plus one by weight. | [Clever][c-score] estimates cost from the workload, excludes unpriced targets and returns `routing_price_unavailable` when no comparable price set exists. Measured latency precedes unknown latency. The load formula agrees. [Loopback coverage][routing] exercises price changes, local observations and held streams. |
| Timeouts and retries | [Request and stream limits][a-time] resolve across model, group and deployment. [Retry counts][a-retry] can vary by target. [Status overrides][a-status] extend the default classification. | [Target deadlines](../core/src/main/java/icu/funkye/clever/llm/LlmTargetTimeouts.java) fit inside the request budget. The [alias retry policy](../core/src/main/java/icu/funkye/clever/llm/LlmRetryPolicy.java) allows up to two same-target retries and up to two fallback targets. Each target can override the alias retry count with 0–5 retries within the nine-attempt inference limit. Configurable provider statuses are 409, 425, 429, 500, 503 and 529. [HTTP tests](../core/src/test/java/icu/funkye/clever/llm/LlmTargetTimeoutHttpTest.java) cover body, first event and idle stalls. A configured pre-response timeout can move to another provider even if the first saw the request. No failover after stream commitment. |
| Health | [Cooldown triggers][a-cool] include status, timeout and transport failures. [Background probes][a-background] can issue real Chat requests. | [Replica-local health](../core/src/main/java/icu/funkye/clever/llm/LlmLocalHealthStore.java) tracks failures and recovery leases. The [two-process probe][routing] exercises a single recovery attempt on one replica, continued eligibility on the peer, all-target 503 and revision changes. [Background checks](../core/src/test/java/icu/funkye/clever/llm/LlmBackgroundHealthHttpTest.java) use a separate fixture. |

### Which target follows a failed first choice?

For [#449](https://github.com/funky-eyes/clever/issues/449), a temporary extension of the [registry HTTP fixture](../core/src/test/java/icu/funkye/clever/llm/LlmRegistryContractTest.java) recorded the attempts that reached loopback providers. H2, PostgreSQL and MySQL produced the same order. The alias listed A, B and C in that order, with weights 1, 3 and 1 in a single priority tier. Five successful requests selected **B, A, B, C, B**. For the next request B returned a retryable HTTP 409. The remaining scenarios each used a new routing revision and a fresh weighted schedule.

| Scenario | Calls in order | Gateway HTTP status |
| --- | --- | --- |
| B refused, no same-target retries | B → A | 200 |
| B refused, one retry on B | B → B → A | 200 |
| B and A refused, no retries | B → A → C | 200 |
| Same refusals, C moved to a lower tier with weight 100, one fallback allowed | B → A | 502 |
| Same tiers and weights, two fallbacks allowed | B → A → C | 200 |

This matters when two alternate providers differ in cost or availability. [Clever](../core/src/main/java/icu/funkye/clever/llm/LlmTargetSelection.java) by default moves the selected target to the front and preserves the relative order of the others. AISIX OSS at `3061a56` [picks the same first target for a fresh schedule](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/routing.rs#L967-L1032), then [walks forward with wraparound](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/routing.rs#L1140-L1148). For the first row its selector gives B → C → A before truncation. This difference is visible even with identical weights. The AISIX comparison uses source inspection only.

To continue from B, set `strategy` to `round_robin` and `fallback_order` to `cyclic` on the versioned [routing policy](llm-registry.md). The [registry HTTP contract](../core/src/test/java/icu/funkye/clever/llm/LlmRegistryContractTest.java) checks the default B → A and the opt-in B → C, B → B → C → A with one retry, and B → A when C is in a lower tier. With only one fallback and both B and C returning 429, the opt-in sequence ends at C with `upstream_rate_limit`. A later strategy change clears the cyclic setting.

### Stable keys and missing values

* **Default routing key.** AISIX [tries a routing header and then the API key ID](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/routing.rs#L141-L146). Clever uses the caller and session ID by default. With no session the same weights gave the five-request cycle above. For an explicit header then cookie chain, [Clever](../core/src/main/java/icu/funkye/clever/llm/LlmRoutingOptions.java) and [AISIX](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/routing.rs#L1192-L1218) use the first available nonempty value and an empty input if both are missing. [Clever's custom key path](../core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) uses team scope and bypasses Chat response caching. The registry fixture rejects ambiguous duplicate selected headers and cookies before dispatch.
* **Stable selection.** Three GraalVM 25 processes each checked the same 10,000 values `key-0` through `key-9999`. Two selector instances used scope `team`, model ID `model` and provider IDs `a`, `b`, `c` with weights 1, 3, 1. One read the header and the other read the cookie. Every full ranking agreed, even after reversing the candidate list. First choices were A 1,998, B 5,948 and C 2,054. Removing B moved exactly its 5,948 keys and preserved all surviving relative orders. This tests Clever's weighted rendezvous behavior. Exact placement on the [AISIX ring](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/routing.rs#L851-L924) remains unverified.
* **Missing policy data.** In the [AISIX evaluator](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/policy_conditions.rs#L716-L778) an absent dimension fails a leaf even if the leaf is negated. Another child can still satisfy an OR group. [Clever's conditional rules](llm-registry.md#conditional-request-quotas) also reject an absent leaf even when negated. A negated group flips its combined result. A missing grouping value such as `tag:missing` still skips the entire policy.
* **Suspension windows.** Both [AISIX](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/rate_limit_policy.rs#L189-L220) and [Clever](../core/src/test/java/icu/funkye/clever/llm/LlmQuotaPolicyTest.java) assign a cross-midnight suspension to the start date. In the Shanghai fixture for December 1, 2026, 22:00 through 09:00, the rule is suspended at 08:59:59 on December 2 and active at 09:00. Fixed request counters roll over on UTC boundaries independently of the local suspension.
* **Health.** In the [background health fixture](../core/src/test/java/icu/funkye/clever/llm/LlmBackgroundHealthHttpTest.java), two checks for the same due primary produced one probe. Its HTTP 503 made the primary unhealthy. A subsequent Chat request succeeded on the fallback. For another primary the configured ignored status is 503. Its 503 leaves the target healthy, while 429 blocks it for the configured 77 seconds. A stalled provider gets status 408, ignored by default and counted as a failure when excluded from `ignore_statuses`. The [local store fixture](../core/src/test/java/icu/funkye/clever/llm/LlmLocalHealthStoreTest.java) checks renewal with a deterministic clock. This covers the tested health store and replica setup only.

The comparisons leave exact target identity across systems, full expression support, credential and OIDC claim mapping, and live provider behavior open. Rate limits remain per instance.

## Admission and shared cache

| Capability | AISIX OSS | Clever behavior and evidence |
| --- | --- | --- |
| Request and token limits | The [limiter][a-limit] checks tokens before dispatch and charges actual usage afterward. The local store counts per process. An optional [Redis store][a-redis] coordinates replicas. | The [standard gateway][c-wire] uses [local admission][c-quota] with [asynchronous settlement][c-async]. A metered attempt provisionally charges one token. [Two independent admission instances](../core/src/test/java/icu/funkye/clever/llm/LlmReplicaQuotaAdmissionTest.java) can each admit one request at RPM 1. After a policy update, warm instances retain local usage and a fresh instance initializes from the supplied settled window. A [configuration comparison][c-window] ignores usage-only changes. |
| Conditional rules | [Policy forms][a-rules] include member scopes, expression trees and multiple grouping dimensions. | [Conditional quotas](llm-registry.md#conditional-request-quotas) support bounded AND, OR and negated conditions, exact selectors, tag and name matching, and per-instance fixed or sliding windows. [Combined limits](../core/src/test/java/icu/funkye/clever/llm/LlmCombinedQuotaTest.java) check request, token and concurrency limits together. All accounting modes keep these counters in process memory, including TPM and TPD. A restart clears them. Choose [completion accounting](../core/src/test/java/icu/funkye/clever/llm/LlmCompletionQuotaTest.java) to add usage to the finishing window. The default reserves one token in the starting window. The [HTTP fixture](../core/src/test/java/icu/funkye/clever/llm/LlmSpendRoutingHttpTest.java) exercises both asynchronous and database accounting. The [legacy direct JDBC fixture](../core/src/test/java/icu/funkye/clever/llm/LlmConditionalQuotaHttpTest.java) covers single fixed request windows only. |
| Cache eligibility and scope | [Memory and Redis policies][a-cache] default to API key isolation, with optional environment-wide reuse. Exact misses may use cosine similarity on text. | [Chat eligibility][c-chat] requires an enabled policy and [eligible failover routes][c-exact]. Streaming, session affinity, tools and multimodal inputs bypass reuse. By default, keys include team, caller, model, route and policy revisions. [Similarity lookup][c-semantic] defaults to one text user message; an explicit option permits bounded plain-text histories with the same role sequence. Cross-caller reuse is unavailable under the default caller scope and possible only through explicit `cache_scope: "team"` within the alias's authorized team. |
| Expiry and purge | [Policy TTL][a-ttl] supports up to seven days. A [purge generation][a-key] invalidates prior entries. Redis [connection errors][a-failure] permit upstream resolution. | [Clever supports TTLs up to seven days](../core/src/main/java/icu/funkye/clever/llm/LlmRegistry.java). [Policy purge][c-purge] advances the revision. [Shared reads][c-db] check expiry against database time and treat storage failures as misses. Semantic matches recheck the selected row generation after searching up to 32 candidates. Physical cleanup removes expired rows. [HTTP coverage][cache] checks caller separation, revision changes, bypass, recovery and revocation. |

### Shared semantic cache across connections

A [#447](https://github.com/funky-eyes/clever/issues/447) experiment exercised the [JDBC cache](../core/src/main/java/icu/funkye/clever/llm/LlmJdbcChatCache.java) with two independent pools on each of PostgreSQL and MySQL. A peer matched the same vector and namespace. A different Chat fingerprint or embedding model version missed. Replacing the source invalidated the peer's old match and prevented it from copying the stale reply to a new exact key. A fresh copy kept the original expiry.

After a two-second entry expired by database time, neither lookup served it, even before physical deletion. Attempts to copy the expired reply both before and after cleanup left the destination empty. Two concurrent operations then competed for each of 96 fresh pairs of slots per engine.

| Concurrent operations | Result per database |
| --- | --- |
| Copy a semantic match to an exact key while writing a fresh exact answer there | All 96 destinations held the fresh answer. |
| Delete expired rows while replacing an expired source with a live vector | All 96 new sources remained searchable. No old generation was readable. |

A new client JVM opened fresh pools against each still-running database and verified all 194 entries, including 97 searchable sources. These storage checks used synthetic bytes and vectors. They leave database restart, policy-level invalidation during a gateway request, managed embeddings and Redis vector search open. The [production module](../core/src/main/java/icu/funkye/clever/persistence/LlmJdbcModule.java) enables shared storage only on PostgreSQL and MySQL.

## Evaluating shared token admission in #365

Keep RPM per process. The [two-JVM recovery probe](https://github.com/funky-eyes/clever/issues/365) recorded two five-token calls against a five-token daily limit, even after the second replica could read the first settlement. A durable usage row alone cannot prevent the next admission on another replica. The following options describe expected coordination costs for an evaluation. None changes the current implementation.

| Option | Additional coordination | Behavior to measure |
| --- | --- | --- |
| Atomic JDBC reservation | Each admitted attempt waits for a transaction covering all applicable limits. Hot callers serialize on the same rows. | Track lock waits and P99 admission latency. Refuse new reservations if the authority is unavailable. |
| Periodic reconciliation | Each replica reads a batch of settled deltas per refresh. No extra synchronous call is required on an ordinary admission. | Measure excess tokens during concurrent bursts, settlement lag, outages and replay. A reconciliation interval alone gives no strict cap. |
| Leased token blocks | Reserve bounded blocks from JDBC and spend them locally. With fully used blocks of size B and token rate T, the ideal refill rate is approximately T/B per second for that limit. | Measure idle capacity stranded on peers, refill stalls, lease epochs and crash recovery. Stop when the local allocation runs out. A safe design must prevent reuse of outstanding allocations after a partition. |

For a strict token ceiling, each attempt needs a defensible upper bound on token consumption before dispatch, plus idempotent settlement and a policy for missing usage. Compare each prototype with the current admission path using the same slow upstream, token mix and concurrency. Run both a hot shared key and many independent keys across two replicas on each supported production database. Capture throughput, end-to-end and admission P99, CPU, memory, database operations, accepted tokens above the limit and unused capacity. Include network loss, restart, replay and revocation. Leave #365 open until there is measured evidence.

## What the tests establish

- [Baseline Storage Matrix](https://github.com/funky-eyes/clever/actions/runs/48945316440/job/150539961048) passed at `2bd1142`. The [routing script][routing] runs two JVMs against PostgreSQL with loopback providers. [The cache gate][matrix] checks both PostgreSQL and MySQL reports and rejects skips. The baseline run predates the additional assertions in this change.
- [The shared cache fixture][cache] uses two HTTP gateways in one JVM with distinct cache pools. It fails one pool while the peer serves a hit, restores the pool, forces one fixture row past expiry, checks exact and semantic misses before cleanup, refills the cache and revokes the caller. Both gateways must reject the revoked token without cache, embedding or Chat access. H2 runs the same assertions with a test table. This exercises the JDBC caller path, without measuring production snapshot propagation.
- The same fixture checks a revocation committed while the second gateway promotes a semantic reply to the exact cache. The embedding attempt has already run. The gateway must recheck the caller, eligible Chat routes and policy before releasing the reply. A revoked token gets 401 without a cache hit header, reply text or another Chat call. A failed optional write can still serve an authorized caller. An aborted request cannot complete as a hit. These checks cannot retract a reply that was already sent or force an earlier snapshot refresh.
- [The snapshot and HTTP plugin fixture](../core/src/test/java/icu/funkye/clever/llm/LlmHttpPluginCrossDatabaseTest.java) uses a TCP proxy to disconnect one gateway from PostgreSQL or MySQL. In its [shared cache scenario](../core/src/test/java/icu/funkye/clever/llm/LlmDatabaseOutageHttpTest.java), an authorized bootstrap caller warms an exact reply and reads it back. After a snapshot refresh fails, the same request reaches the provider once and returns a new reply. Once JDBC connectivity returns, the gateway reports one successful provider attempt for that request and serves the original unexpired reply without another dispatch. After the gateway observes revocation, the same request must return HTTP 401 without revealing the reply or contacting the provider. The database process stays up throughout.
- [Database restart coverage](../scripts/smoke_llm_database_outage.py) uses two JVMs in the default `memory` mode and one in `database` mode against each disposable PostgreSQL and MySQL database in the [Storage Matrix](../.github/workflows/storage-matrix.yml). During the same database stop, each `memory` replica must serve one human-delegated request and two bootstrap requests within the snapshot outage window. The `database` instance must reject the same human delegation with HTTP 503 and zero upstream requests. After restart, the opposite `memory` replica must report one successful five-token attempt for each distinct request ID. B then revokes the bootstrap token while A has a request in flight. Both must observe revocation and reject new requests without upstream traffic.
- On the recovered database, a separate human-delegated token has a five-token daily limit. After B sees A’s first five-token settlement, the probe reports whether B admits a request (HTTP 200) or denies it (HTTP 429). Every admission must dispatch once and settle. Every denial must identify the daily limit and dispatch nothing. Within one UTC day each replica that admitted a request must refuse the next one. A day change makes the observation inconclusive. The [original PostgreSQL observations](https://github.com/funky-eyes/clever/issues/365#issuecomment-7460327952) describe why settled usage can differ from the counters used for admission.

The restart probe uses a loopback provider with Chat caching disabled. Shared cache behavior during a full database stop, live provider timing, throughput and deployment-wide consistency remain unverified.

[a-select]: https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-core/src/models/routing.rs#L9-L40
[a-hash]: https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-core/src/models/routing.rs#L79-L146
[a-score]: https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-proxy/src/routing.rs#L1246-L1299
[a-time]: https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-proxy/src/routing.rs#L387-L445
[a-retry]: https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-proxy/src/routing.rs#L246-L286
[a-status]: https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-proxy/src/routing.rs#L58-L108
[a-cool]: https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-proxy/src/cooldown.rs#L36-L118
[a-background]: https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-proxy/src/background.rs#L12-L44
[a-limit]: https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-ratelimit/src/limiter.rs#L1-L21
[a-redis]: https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-ratelimit/src/store/redis.rs#L166-L268
[a-rules]: https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-core/src/models/rate_limit_policy.rs#L1-L33
[a-cache]: https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-core/src/models/cache_policy.rs#L18-L58
[a-ttl]: https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-core/src/models/cache_policy.rs#L117-L163
[a-key]: https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-cache/src/key.rs#L44-L59
[a-failure]: https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-cache/src/redis.rs#L1-L13
[c-select]: https://github.com/funky-eyes/clever/blob/2bd11423859a696b58d00a6af94396db7f17487e/core/src/main/java/icu/funkye/clever/llm/LlmTargetSelection.java#L35-L70
[c-hash]: https://github.com/funky-eyes/clever/blob/2bd11423859a696b58d00a6af94396db7f17487e/core/src/main/java/icu/funkye/clever/llm/LlmTargetSelection.java#L143-L166
[c-score]: https://github.com/funky-eyes/clever/blob/2bd11423859a696b58d00a6af94396db7f17487e/core/src/main/java/icu/funkye/clever/llm/LlmTargetSelection.java#L73-L117
[c-wire]: https://github.com/funky-eyes/clever/blob/2bd11423859a696b58d00a6af94396db7f17487e/core/src/main/java/icu/funkye/clever/ApplicationRoutes.java#L869-L889
[c-async]: https://github.com/funky-eyes/clever/blob/2bd11423859a696b58d00a6af94396db7f17487e/core/src/main/java/icu/funkye/clever/llm/LlmAsyncUsageStore.java#L13-L38
[c-quota]: https://github.com/funky-eyes/clever/blob/2bd11423859a696b58d00a6af94396db7f17487e/core/src/main/java/icu/funkye/clever/llm/LlmLocalQuotaAdmission.java#L68-L184
[c-window]: https://github.com/funky-eyes/clever/blob/2bd11423859a696b58d00a6af94396db7f17487e/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmQuotaSnapshot.java#L39-L49
[c-chat]: https://github.com/funky-eyes/clever/blob/2bd11423859a696b58d00a6af94396db7f17487e/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L685-L702
[c-exact]: https://github.com/funky-eyes/clever/blob/2bd11423859a696b58d00a6af94396db7f17487e/core/src/main/java/icu/funkye/clever/llm/LlmExactChatCache.java#L86-L142
[c-semantic]: https://github.com/funky-eyes/clever/blob/2bd11423859a696b58d00a6af94396db7f17487e/core/src/main/java/icu/funkye/clever/llm/LlmSemanticChatCache.java#L160-L172
[c-purge]: https://github.com/funky-eyes/clever/blob/2bd11423859a696b58d00a6af94396db7f17487e/core/src/main/java/icu/funkye/clever/llm/LlmManagementApi.java#L995-L1004
[c-db]: https://github.com/funky-eyes/clever/blob/2bd11423859a696b58d00a6af94396db7f17487e/core/src/main/java/icu/funkye/clever/llm/LlmJdbcChatCache.java#L74-L193
[routing]: ../scripts/smoke_llm_routing.py
[cache]: ../core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java
[matrix]: https://github.com/funky-eyes/clever/blob/2bd11423859a696b58d00a6af94396db7f17487e/.github/workflows/storage-matrix.yml#L79-L98
