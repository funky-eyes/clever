# LLM routing, quotas and Chat caches across replicas

[Issue #365](https://github.com/funky-eyes/clever/issues/365) compares the public gateway in [AISIX OSS `11bf123`](https://github.com/api7/aisix/tree/11bf123f094da132ba17c600839583dfdffa925d) with [Clever `2bd1142`](https://github.com/funky-eyes/clever/tree/2bd11423859a696b58d00a6af94396db7f17487e). The [baseline in #354](https://github.com/funky-eyes/clever/issues/354) excludes plugins, commercial budgets and managed services. The [subsequent AISIX changes](https://github.com/api7/aisix/compare/11bf123f094da132ba17c600839583dfdffa925d...3061a56f4bd1bdd81d026d8065b777a2e18deec3) include routing and cache key edits. The comparisons below use the pinned revision.

**Deployment boundary.** Two Clever replicas can share eligible Chat replies through PostgreSQL or MySQL. By default each gateway uses its own quota counters. Both accounting modes keep request rates, concurrency and routing signals local. Routing a caller to a stable gateway can reduce split counting. Choosing an upstream target inside that gateway cannot provide this affinity. See the [quota operating guidance](llm-registry.md#caller-model-and-provider-quotas) and the [decision on per-instance RPM](https://github.com/funky-eyes/clever/issues/365#issuecomment-7473882053).

## Choose a billing topology

[Issue #427](https://github.com/funky-eyes/clever/issues/427) adds an optional shared reservation path. Both modes use the existing JDBC ledger and require no Redis. See [accounting strategies and recovery](llm-accounting-strategies.md) for implementation details. Choose one mode for all gateways serving the same quotas and budgets. In the operator properties file set

```properties
clever.llm.accounting.mode=database
```

The environment variable `CLEVER_LLM_ACCOUNTING_MODE` overrides the file. The default is `local`. Other values besides `local` and `database` fail startup. To switch, stop new admissions, drain live streams, retry queues and journals, reconcile pending attempts, then restart all serving replicas in the new mode. Use a fresh journal directory per process for the new mode. Keep the old mode and key for replay of old entries. Mixing modes lets a local gateway bypass shared reservations.

| Priority | Mode and deployment | Trade-off |
| --- | --- | --- |
| Low latency and availability during a database outage | `local`, active/active with load balancer affinity by stable caller ID | Usable while snapshots remain valid and delivery policy allows. Remapping and shared model or team limits can split counters. |
| Billing with a single serving gateway | `local`, one active with a warm standby, asynchronous delivery and an encrypted persistent journal | Fence the old active and verify delivery before handover. |
| Multiple serving gateways need a shared view of reservations | `database`, all replicas on the same writable primary | Each admission waits for commit. Provision the primary for simultaneous reservations and settlements, including contention on popular callers and teams. |

### Database accounting

A short transaction before dispatch checks token quotas in caller, model and provider order, records the pending attempt and reserves any applicable monetary holds at the selected rates. The database clock determines token windows. A peer immediately sees committed holds. The gateway releases the connection before calling the provider. RPM, conditional request rules and concurrency stay local, including their counters after a restart. Authentication and routing still use snapshots. An exhausted limit returns HTTP 429. If the gateway cannot confirm admission it refuses dispatch with HTTP 503 `budget_unverified`, even with `CLEVER_LLM_BUDGET_FAIL_MODE=sticky`.

A second transaction settles the original request ID and attempt number once. A metered attempt reserves **one token** and the configured monetary hold. Actual usage can exceed either, so leave headroom for in-flight work. Streaming adapters may hand terminal processing to a worker after output reaches the client. Until settlement the reservation remains visible. An expired monetary hold with unknown usage counts as uncertain spend in its budget window.

A failed terminal write retries only settlement. The optional journal reserves capacity before dispatch and persists unconfirmed completions for replay. Without it, bounded in-memory retries can be lost. A crash before the terminal event is captured can leave an unresolved pending attempt. Reconcile those with provider records before releasing holds. Monitor `clever_llm_usage_write_failures_total` and inspect pending attempts. A lost commit acknowledgement may require reconciliation even when the client received a 503.

### Accounting cost on loopback PostgreSQL

A two-JVM comparison for [#427](https://github.com/funky-eyes/clever/issues/427) measured the gateway accounting calls on Apple Silicon with GraalVM 25.0.3, G1, 1,300 MiB maximum heap per process, eight workers and a 12-connection pool each. PostgreSQL 16.16 ran on the same machine with `fsync` and `synchronous_commit` enabled. Each synthetic Chat completion reported five tokens immediately. Both modes used fixed policy snapshots with high limits and no journal. Times below exclude worker scheduling, HTTP, provider latency and snapshot refresh. Local completion includes enqueueing. Database completion includes the settlement commit.

| Load across both JVMs | Mode | Admission P50 / P99 (ms) | Admission + completion P50 / P99 (ms) |
| --- | --- | --- | --- |
| One caller, 500/s | local | 0.004 / 0.029 | 0.010 / 0.060 |
| One caller, 500/s | database | 0.743 / 4.106 | 1.264 / 10.434 |
| 64 callers, 500/s | local | 0.005 / 0.036 | 0.012 / 0.062 |
| 64 callers, 500/s | database | 0.738 / 1.273 | 1.243 / 2.067 |
| Model quota and one team budget, 100/s | local | 0.061 / 0.226 | 0.095 / 0.325 |
| Model quota and one team budget, 100/s | database | 2.331 / 4.577 | 3.208 / 6.141 |

After a two-second warm-up per case, each case ran three four-second rounds with alternating order. Percentiles pool both JVMs across measured rounds. Single-caller database admission P99 varied from 1.235 to 11.302 to 1.436 ms. The budget case also changes the load and quota scope. Measure representative data volumes, network distance, journal settings and contention before sizing a deployment.

In a separate burst of 2,000 attempts, median throughput over three rounds including queue drain was 3,114/s local and 2,172/s database for one caller, and 5,979/s local and 6,988/s database for 64 callers. These short bursts measure time to drain a finite batch. Across both experiments including warm-up, the ledger contained 62,800 unique requests and 314,000 tokens, matching the quota totals.

### Local accounting

[Phase-one billing](https://github.com/funky-eyes/clever/issues/418) uses one primary database for the ledger. Each JDBC gateway admits inference against its local snapshot and reserves money locally. Terminal events reach the database asynchronously. A warm peer incorporates changed monetary totals on the next successful refresh that reads those commits. A balance update alone does not invalidate an unchanged routing policy. Requests already admitted can complete, and a final charge can exceed its hold.

| Deployment | When to choose it | Operating boundary |
| --- | --- | --- |
| Single gateway | One process can handle peak demand and planned downtime is acceptable. | All reservations use one process. Allow headroom for outstanding attempts. Preserve its journal volume over restarts and verify replay before reopening traffic. |
| One public active, one warm standby | Continuity matters and one gateway can serve the full load. | Keep both processes running. Use the external load balancer and network rules to admit public inference on exactly one. The standby refreshes its normal snapshots. Clever has no automatic leader election or fencing. |
| Active/active | Throughput or availability outweighs short-term overspend risk. | Each replica can reserve the same remaining balance while requests, delivery and refresh overlap. Leave a margin for bursts and outages. If a strict global ceiling is required, enforce it with a shared atomic reservation mechanism outside this gateway. |

Use matching versions, migrations, policy settings, clocks, JWT signing keys, credential encryption keys and, when enabled, attribution keys on both gateways. Connect both to the same writable primary. Give each gateway an exclusive persistent [usage journal](llm-registry.md#billing-delivery-and-local-replay) and keep its own journal key available for recovery. A standby never reads another running process's journal.

Monetary budgets and [#365 token quotas](https://github.com/funky-eyes/clever/issues/365) have different propagation rules. A settled charge can stop later admissions on a warm peer. RPM, TPM, daily tokens and concurrent requests still use per-process counters. Caller affinity can reduce split counting. It cannot coordinate different callers sharing a budget. Neither the billing failure mode `sticky` nor a sticky upstream routing strategy selects a gateway leader.

Scoped budget refresh groups caller and provider totals by team, scope, currency and window boundaries. More distinct periods and timezones can produce more groups. Volume of matching ledger rows, distinct subjects, database capacity, refresh cadence, journal sync latency and delivery backlog still affect throughput. Measure peak load and recovery time with your own policy mix. A configured refresh interval alone gives no bound on commit-to-admission delay during failure.

## Active and standby handover

These steps apply to `local` accounting.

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
| Sticky target | [Ketama and an ordered key chain][a-hash] support named headers, cookies, API key IDs and client IPs. | [Weighted rendezvous][c-hash] uses caller ID and `X-Clever-Session-ID`. Without a session it uses weighted round robin. The [probe][routing] compares 32 keys on two replicas. Arbitrary hash sources and identical ring placement are unsupported. |
| Cost, latency and load | [The ranking functions][a-score] sum input and output unit prices, rank missing prices last, probe unmeasured targets first for latency and divide in-flight work plus one by weight. | [Clever][c-score] estimates cost from the workload, excludes unpriced targets and returns `routing_price_unavailable` when no comparable price set exists. Measured latency precedes unknown latency. The load formula agrees. [Loopback coverage][routing] exercises price changes, local observations and held streams. |
| Timeouts and retries | [Request and stream limits][a-time] resolve across model, group and deployment. [Retry counts][a-retry] can vary by target. [Status overrides][a-status] extend the default classification. | [Target deadlines](../core/src/main/java/icu/funkye/clever/llm/LlmTargetTimeouts.java) fit inside the request budget. The [alias retry policy](../core/src/main/java/icu/funkye/clever/llm/LlmRetryPolicy.java) allows up to two same-target retries and up to two fallback targets. Configurable provider statuses are 429, 503 and 529. Independent retry counts per target and arbitrary status lists are unsupported. [HTTP tests](../core/src/test/java/icu/funkye/clever/llm/LlmTargetTimeoutHttpTest.java) cover body, first event and idle stalls. A configured pre-response timeout can move to another provider even if the first saw the request. No failover after stream commitment. |
| Health | [Cooldown triggers][a-cool] include status, timeout and transport failures. [Background probes][a-background] can issue real Chat requests. | [Replica-local health](../core/src/main/java/icu/funkye/clever/llm/LlmLocalHealthStore.java) tracks failures and recovery leases. The [two-process probe][routing] exercises a single recovery attempt on one replica, continued eligibility on the peer, all-target 503 and revision changes. [Background checks](../core/src/test/java/icu/funkye/clever/llm/LlmBackgroundHealthHttpTest.java) use a separate fixture. |

## Admission and shared cache

| Capability | AISIX OSS | Clever behavior and evidence |
| --- | --- | --- |
| Request and token limits | The [limiter][a-limit] checks tokens before dispatch and charges actual usage afterward. The local store counts per process. An optional [Redis store][a-redis] coordinates replicas. | The [pinned gateway][c-wire] uses [local admission][c-quota] with [asynchronous settlement][c-async]. A metered attempt provisionally charges one token. [Two independent admission instances](../core/src/test/java/icu/funkye/clever/llm/LlmReplicaQuotaAdmissionTest.java) can each admit one request at RPM 1. After a policy update, warm instances retain local usage and a fresh instance initializes from the supplied settled window. A [configuration comparison][c-window] ignores usage-only changes. |
| Conditional rules | [Policy forms][a-rules] include member scopes, expression trees and multiple grouping dimensions. | [Clever rules](../core/src/main/java/icu/funkye/clever/llm/LlmQuotaPolicy.java) match caller, model and provider, group by caller or team, and limit requests in second, minute, hour or day windows. Full AISIX expression and grouping support remains outside this contract. [Synchronous JDBC tests](../core/src/test/java/icu/funkye/clever/llm/LlmConditionalQuotaHttpTest.java) check active policy edits and 429 responses. That path uses a different admission mechanism. |
| Cache eligibility and scope | [Memory and Redis policies][a-cache] default to API key isolation, with optional environment-wide reuse. Exact misses may use cosine similarity on text. | [Chat eligibility][c-chat] requires an enabled policy and [eligible failover routes][c-exact]. Streaming, session affinity, tools and multimodal inputs bypass reuse. Keys include team, caller, model, route and policy revisions. [Similarity lookup][c-semantic] requires one text user message. Cross-caller reuse is unsupported. |
| Expiry and purge | [Policy TTL][a-ttl] supports up to seven days. A [purge generation][a-key] invalidates prior entries. Redis [connection errors][a-failure] permit upstream resolution. | [Clever caps TTL at one hour](../core/src/main/java/icu/funkye/clever/llm/LlmExactChatCache.java#L26). [Policy purge][c-purge] advances the revision. [Shared reads][c-db] check expiry against database time and treat storage failures as misses. Semantic matches recheck the selected row generation after searching up to 32 candidates. Physical cleanup removes expired rows. [HTTP coverage][cache] checks caller separation, revision changes, bypass, recovery and revocation. |

## What the tests establish

- [Shared admission](../core/src/test/java/icu/funkye/clever/llm/LlmDatabaseAccountingTest.java) races two independent pools for the last token, checks monetary holds and verifies settlement replay. [HTTP tests](../core/src/test/java/icu/funkye/clever/llm/LlmDatabaseAccountingHttpTest.java) cover buffered and streaming Chat, including exhaustion and an unavailable accounting store with a warm snapshot.

- [Baseline Storage Matrix](https://github.com/funky-eyes/clever/actions/runs/48945316440/job/150539961048) passed at `2bd1142`. The [routing script][routing] runs two JVMs against PostgreSQL with loopback providers. [The cache gate][matrix] checks both PostgreSQL and MySQL reports and rejects skips. The baseline run predates the additional assertions in this change.
- [The shared cache fixture][cache] uses two HTTP gateways in one JVM with distinct cache pools. It fails one pool while the peer serves a hit, restores the pool, forces one fixture row past expiry, checks exact and semantic misses before cleanup, refills the cache and revokes the caller. Both gateways must reject the revoked token without cache, embedding or Chat access. H2 runs the same assertions with a test table. This exercises the JDBC caller path, without measuring production snapshot propagation.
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
