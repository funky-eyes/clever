# LLM routing, quotas and Chat caches across replicas

[Issue #365](https://github.com/funky-eyes/clever/issues/365) compares the public gateway in [AISIX OSS `11bf123`](https://github.com/api7/aisix/tree/11bf123f094da132ba17c600839583dfdffa925d) with [Clever `2bd1142`](https://github.com/funky-eyes/clever/tree/2bd11423859a696b58d00a6af94396db7f17487e). The [baseline in #354](https://github.com/funky-eyes/clever/issues/354) excludes plugins, commercial budgets and managed services. The [subsequent AISIX changes](https://github.com/api7/aisix/compare/11bf123f094da132ba17c600839583dfdffa925d...3061a56f4bd1bdd81d026d8065b777a2e18deec3) include routing and cache key edits. The comparisons below use the pinned revision.

**Deployment boundary.** Two Clever replicas can share eligible Chat replies through PostgreSQL or MySQL. Each gateway measures its own routing signals and enforces RPM, conditional rate limits and concurrency per process in both accounting modes. Routing a caller to a stable gateway can reduce split counting. Choosing an upstream target inside that gateway cannot provide this affinity. See the [quota operating guidance](llm-registry.md#caller-model-and-provider-quotas) and the [decision on per-instance RPM](https://github.com/funky-eyes/clever/issues/365#issuecomment-7473882053).

## Choose a billing topology

Set `clever.llm.accounting.mode=local` or `clever.llm.accounting.mode=database` in `clever.properties`. At startup `CLEVER_LLM_ACCOUNTING_MODE` overrides the selected file. An absent setting defaults to `local`. Blank or unsupported values fail startup. Use one mode across the deployment.

| Deployment | When to choose it | Operating boundary |
| --- | --- | --- |
| Single gateway, `local` | One process can handle peak demand and planned downtime is acceptable. | All reservations use one process. Allow headroom for outstanding attempts. Preserve its journal volume over restarts and verify replay before reopening traffic. |
| One public active, one warm standby, `local` | Continuity matters and one gateway can serve the full load. | Keep both processes running. Use the external load balancer and network rules to admit public inference on exactly one. The standby refreshes its normal snapshots. Clever has no automatic leader election or fencing. |
| Active/active, `local` | Throughput or availability outweighs short-term overspend risk. | Each replica can reserve the same remaining balance while requests, delivery and refresh overlap. Leave a margin for bursts and outages. |
| Active/active, `database` | Gateways must share token balances and monetary holds. | Use one highly available writable PostgreSQL or MySQL primary. Allow for database round trips and contention on popular accounts. |

Use matching versions, migrations, policy settings, clocks, JWT signing keys, credential encryption keys and, when enabled, attribution keys on both gateways. Connect both to the same writable primary.

### Database accounting

Before dispatch, a short transaction reserves the applicable token windows and budget holds, captures the price and records the pending attempt. A refusal rolls back the transaction. Exhausted limits return HTTP 429. If Clever cannot verify admission against the primary, it returns HTTP 503 without dispatch or fallback to local accounting. `CLEVER_LLM_BUDGET_FAIL_MODE` controls asynchronous delivery only. Database mode rejects any nonblank `CLEVER_LLM_USAGE_JOURNAL_DIR`, `CLEVER_LLM_USAGE_JOURNAL_KEY` or `CLEVER_LLM_USAGE_JOURNAL_CAPACITY` at startup.

The transaction releases its connection and locks before inference, including streams and Realtime sessions. On completion a second transaction reconciles tokens and spend together by request ID and attempt number. Repeating settlement for the same attempt cannot charge it twice. For a daily limit of five tokens, once A settles five, B rejects the next metered attempt in that window. **Allow headroom.** Several requests can each reserve one token before any of them finishes. Their actual usage and final cost can exceed the reservations.

**Recovery.** After a timeout, process loss or uncertain commit, restore the writable primary and check each affected request ID and attempt against the ledger and provider records. Use the ledger checks in [handover](#active-and-standby-handover). A pending attempt may still be streaming. When a hold expires, its amount moves to uncertain spend and still counts against the original budget window. A later completion can settle it. Check the originating gateway before treating it as interrupted. Keep unknown usage separate from zero and include uncertain holds in reconciliation. Transient SQL settlement failures use the bounded in-memory retry queue (`CLEVER_LLM_USAGE_WRITE_QUEUE_CAPACITY`, `CLEVER_LLM_USAGE_WRITE_MAX_RETRIES`, `CLEVER_LLM_USAGE_WRITE_RETRY_INTERVAL_MS`). If retries are exhausted or the queue fills, the attempt remains pending. Investigate the outstanding record before reopening affected traffic. Never repeat inference to repair a charge.

### Switching modes

1. Block new inference on all replicas. Drain requests, streams and Realtime sessions with the old workers still running. Wait for delivery retries and replay outstanding journals in `local` mode using their original volumes and keys.
2. Reconcile the last attempts, holds and spend on the primary. Local token counters live in memory. Plan the change at a quota reset or account for the remaining allowance separately.
3. Stop the old writers. Remove the journal settings before enabling `database`. Start every replica in the same mode, check readiness and verify admission and settlement on a dedicated team before restoring traffic. Follow the same drain and reconciliation steps for rollback.

### Local accounting

[Phase-one billing](https://github.com/funky-eyes/clever/issues/418) uses a local snapshot and local monetary reservations. Terminal events reach the ledger asynchronously. A warm peer incorporates changed monetary totals on the next successful refresh that reads those commits. A balance update alone does not invalidate an unchanged routing policy. Requests already admitted can complete, and a final charge can exceed its hold.

For durable replay, give each gateway an exclusive persistent [usage journal](llm-registry.md#billing-delivery-and-local-replay) and keep its own journal key available for recovery. A standby never reads another running process's journal.

Monetary budgets and [#365 token quotas](https://github.com/funky-eyes/clever/issues/365) have different propagation rules. A settled charge can stop later admissions on a warm peer. RPM, TPM, daily tokens and concurrent requests still use per-process counters. Caller affinity can reduce split counting. It cannot coordinate different callers sharing a budget. Neither the billing failure mode `sticky` nor a sticky upstream routing strategy selects a gateway leader.

Scoped budget refresh groups caller and provider totals by team, scope, currency and window boundaries. More distinct periods and timezones can produce more groups. Volume of matching ledger rows, distinct subjects, database capacity, refresh cadence, journal sync latency and delivery backlog still affect throughput. Measure peak load and recovery time with your own policy mix. A configured refresh interval alone gives no bound on commit-to-admission delay during failure.

### PostgreSQL accounting benchmark

[The benchmark](../core/src/test/java/icu/funkye/clever/llm/LlmAccountingBenchmark.java) ran two stores with independent JDBC pools in one GraalVM 25 JVM against one PostgreSQL database. Eight closed-loop workers shared one team budget and model quota or each used a separate team and model. Each case warmed up with 128 requests, then measured 1,024 synthetic Chat attempts on fresh accounts (three input and two output tokens each). This single run covers accounting only. It excludes HTTP, inference, streaming and inter-pod networking.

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

A scoped budget per caller and a separate quota per model still share a team lock. Database accounting takes the [team row during spend reservation](../core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmSpendStore.java#L401-L419) and [again during settlement](../core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmSpendStore.java#L566-L578). With a shared model quota, sampled waits concentrated on quota SQL earlier in the transaction. The team lock still applies in that case.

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

A separate SQL probe used [the team and caller sums](../core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmSpendStore.java#L722-L768) with one matching team, caller, currency and window. The [team sum](../core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmSpendStore.java#L45-L60) reads spend alone. The caller sum joins usage on request ID and attempt. Both processed the full matching history.

| Query and PostgreSQL plan | 100,000 charges (ms) | 1,000,000 charges (ms) |
| --- | ---: | ---: |
| Team, custom sequential scan | 67 | 585 |
| Team, generic index scan | 70 | 801 |
| Caller, custom hash join | 181 | 2,885 |
| Caller, generic nested loop | 1,641 | 20,002 |

The caller query switched from a hash join to a nested loop during repeated prepared executions with automatic plan selection. To isolate that choice, a second pass alternated `force_custom_plan` and `force_generic_plan` in the measurement session. At one million charges the nested loop looked up a usage row per charge. Median shared buffer hits plus reads reached 4,022,018 compared with 39,655 for the hash join. These counts include repeated visits to the same page.

The SQL probe used the migrated PostgreSQL 16.16 tables and indexes on a separate node with one CPU, 850 MiB, 128 MiB shared buffers and 4 MiB work memory. Each settled row contributed USD 0.000005. Both queries returned USD 0.50 and USD 5.00 for the two sizes, with no holds. After `ANALYZE` and a warm-up, each cell reports the median of three `EXPLAIN (ANALYZE, BUFFERS, TIMING OFF)` executions. These isolated query times exclude the rest of admission. Selectivity, the JDBC preparation lifecycle and database resources affect plan choice. Neither plan bounds the work per caller as the active ledger grows.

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

## Admission and shared cache

| Capability | AISIX OSS | Clever behavior and evidence |
| --- | --- | --- |
| Request and token limits | The [limiter][a-limit] checks tokens before dispatch and charges actual usage afterward. The local store counts per process. An optional [Redis store][a-redis] coordinates replicas. | The [standard gateway][c-wire] uses [local admission][c-quota] with [asynchronous settlement][c-async]. A metered attempt provisionally charges one token. [Two independent admission instances](../core/src/test/java/icu/funkye/clever/llm/LlmReplicaQuotaAdmissionTest.java) can each admit one request at RPM 1. After a policy update, warm instances retain local usage and a fresh instance initializes from the supplied settled window. A [configuration comparison][c-window] ignores usage-only changes. |
| Conditional rules | [Policy forms][a-rules] include member scopes, expression trees and multiple grouping dimensions. | [Clever rules](../core/src/main/java/icu/funkye/clever/llm/LlmQuotaPolicy.java) match caller, model, provider and, for team policies, verified member. Rules group by team, member, caller, model, provider, provider key or account/provider tags in combinations of up to eight and limit requests in second, minute, hour or day windows. Missing grouping values skip that policy. Arbitrary expressions remain unsupported. [Synchronous JDBC tests](../core/src/test/java/icu/funkye/clever/llm/LlmConditionalQuotaHttpTest.java) check active policy edits and 429 responses. That path uses a different admission mechanism. |
| Cache eligibility and scope | [Memory and Redis policies][a-cache] default to API key isolation, with optional environment-wide reuse. Exact misses may use cosine similarity on text. | [Chat eligibility][c-chat] requires an enabled policy and [eligible failover routes][c-exact]. Streaming, session affinity, tools and multimodal inputs bypass reuse. By default, keys include team, caller, model, route and policy revisions. [Similarity lookup][c-semantic] defaults to one text user message; an explicit option permits bounded plain-text histories with the same role sequence. Cross-caller reuse is unavailable under the default caller scope and possible only through explicit `cache_scope: "team"` within the alias's authorized team. |
| Expiry and purge | [Policy TTL][a-ttl] supports up to seven days. A [purge generation][a-key] invalidates prior entries. Redis [connection errors][a-failure] permit upstream resolution. | [Clever supports TTLs up to seven days](../core/src/main/java/icu/funkye/clever/llm/LlmRegistry.java). [Policy purge][c-purge] advances the revision. [Shared reads][c-db] check expiry against database time and treat storage failures as misses. Semantic matches recheck the selected row generation after searching up to 32 candidates. Physical cleanup removes expired rows. [HTTP coverage][cache] checks caller separation, revision changes, bypass, recovery and revocation. |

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
- [The snapshot and HTTP plugin fixture](../core/src/test/java/icu/funkye/clever/llm/LlmHttpPluginCrossDatabaseTest.java) uses a TCP proxy to disconnect one gateway from PostgreSQL or MySQL. In its [shared cache scenario](../core/src/test/java/icu/funkye/clever/llm/LlmDatabaseOutageHttpTest.java), an authorized bootstrap caller warms an exact reply and reads it back. After a snapshot refresh fails, the same request reaches the provider once and returns a new reply. Once JDBC connectivity returns, the gateway reports one successful provider attempt for that request and serves the original unexpired reply without another dispatch. After the gateway observes revocation, the same request must return HTTP 401 without revealing the reply or contacting the provider. The database process stays up throughout.
- [Database restart coverage](../scripts/smoke_llm_database_outage.py) starts two JVMs against each disposable PostgreSQL and MySQL database in the [Storage Matrix](../.github/workflows/storage-matrix.yml). Both replicas must discover the same bootstrap grant locally and dispatch one warm Chat each. During a single database stop, both must reject the human-delegated caller with HTTP 503 without dispatch and each must serve two bootstrap requests. After restart, the opposite replica must report one successful five-token attempt for each distinct request ID. B then revokes the bootstrap token while A has a request in flight. Both must observe revocation and reject new requests without upstream traffic.
- On the recovered database, the human-delegated caller has a five-token daily limit. After B sees A’s first five-token settlement, the probe reports whether B admits a request (HTTP 200) or denies it (HTTP 429). Every admission must dispatch once and settle. Every denial must identify the daily limit and dispatch nothing. Within one UTC day each replica that admitted a request must refuse the next one. A day change makes the observation inconclusive. The [original PostgreSQL observations](https://github.com/funky-eyes/clever/issues/365#issuecomment-7460327952) describe why settled usage can differ from the counters used for admission.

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
