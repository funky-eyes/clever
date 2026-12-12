# LLM accounting strategies

The [deployment guide](llm-replica-contract.md#choose-a-billing-topology) covers configuration and operating limits. This note describes the implementation of [#427](https://github.com/funky-eyes/clever/issues/427).

## Where the backend is selected

`LlmAsyncUsageStore.configured` selects one final [strategy](../core/src/main/java/icu/funkye/clever/llm/LlmAccountingStrategy.java) at startup. The store remains the gateway adapter for usage, local routing observations and explanation delivery. Adapters for Chat, SSE, audio and Realtime use the same usage contract. They have no backend switch.

| Responsibility | Local | Database |
| --- | --- | --- |
| Request rates, conditional limits and concurrency | In-process | In-process |
| Token quota | In-process provisional unit and later adjustment | Atomic debit on the primary and later adjustment |
| Spend | In-process hold using the price snapshot | Hold and price recorded with the pending attempt |
| Terminal event | Submit for deferred admission and settlement | Settle the committed reservation directly. Build a recovery event only on failure. |
| Journal replay | Restore deferred accounting with the original scope, rate and price data | Settle only. A missing admission requires investigation. |
| Tracking capacity exhausted | Without a journal, best-effort delivery can lose a record | Reject before reserving on the primary |

## Attempt ownership

The gateway claims the request ID and attempt number before touching counters. A failed duplicate claim owns nothing and must never undo the winner's charges. While the backend is reserving, the entry cannot be finished or evicted. Local rate charges stay refundable through a database wait, including a wait longer than the routing lease.

Only a successful reservation activates the entry. A terminal callback claims it once and the owner remains registered until settlement or handoff returns. The per-entry monitor protects only this transition. Database I/O, journal synchronization and upstream inference run outside it. Backend refusal rolls back local rates and releases the caller's tracking and journal slots. A journal submission transfers the slot to the writer, even if the submitting thread times out waiting for confirmation.

The local strategy without a journal can evict an expired stream under pressure after admitting another request. An untracked completion still reconciles local counters where available, but its usage event can be lost. A rejected request cannot trigger eviction. The database strategy always needs a tracking slot. Successful settlement frees the unused journal slot. A lost database acknowledgement can be retried by attempt key without dispatching inference again.

## Extending the backend

A new strategy must define how to reserve, settle, replay and bind its journal. Register the concrete implementation in the startup switch and add its configuration validation. Keep the strategy type stable for the lifetime of the gateway. Avoid a request-time registry lookup or dynamic class loading. Preserve the transaction boundary between token and monetary limits and specify how to reconcile an uncertain commit with the durable ledger. A future Redis implementation would need an explicit consistency and recovery protocol across Redis and JDBC. No Redis backend is enabled by this change.

## Performance checks

Local quota checks use a concurrency counter per scope. A lower bound on the next lease expiry avoids scanning live requests on ordinary admissions. Expiry and capacity cleanup can still scan the active set. Collection of deferred scope and conditional rate information reuses the selection pass. Stored attempts release references to quota and budget snapshots before publication.

Measure each mode in a separate JVM. Compare the local Java path using the same event consumer, workload, warm-up and heap settings. Include overlapping streams and report per-thread allocations separately from wall time. Check production JDBC behavior with a real database. For inlining, correlate JFR `jdk.CompilerInlining` with successful level-4 JVMCI `jdk.Compilation` events by compilation ID within the same recording. Early parser decisions can precede later inlining. An observed inline decision applies to that compiled call site and workload. Different runtime profiles can produce different decisions.

[Lifecycle tests](../core/src/test/java/icu/funkye/clever/llm/LlmAccountingLifecycleTest.java) exercise duplicate ownership, capacity pressure and interrupted admission. [Replay tests](../core/src/test/java/icu/funkye/clever/llm/LlmAccountingRecoveryTest.java) exercise journal isolation in both directions. [Database contracts](../core/src/test/java/icu/funkye/clever/llm/LlmDatabaseAccountingTest.java) cover competing gateways and PostgreSQL row contention.
