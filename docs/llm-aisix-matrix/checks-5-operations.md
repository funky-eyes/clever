# Identity, accounting and operations

[All checks](checks.md) · [Review criteria](README.md)

## Identity, local limits and replication

### Q01

**Identity provider vocabulary** · Difference · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

AISIX exposes multiple issuer and JWT options including HMAC. Clever's documented inference OIDC path verifies RS256 via discovery and JWKS. Confirm the identity claim, allowed audiences, expiry and key refresh with controlled credentials.

**0.4.0 review · Environment check.** Identify the required cloud or identity mode before enabling any additional credential source. A controlled exchange cannot qualify an account.

- AISIX OSS — [oidc_provider.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/oidc_provider.rs) · [jwt.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jwt.rs) · [jwt-auth test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/jwt-auth-e2e.test.ts) · [jwt-hmac-auth test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/jwt-hmac-auth-e2e.test.ts) · [jwt-binding-updates test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/jwt-binding-updates-e2e.test.ts)
- Clever JVM — [LlmOidcCallers](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/auth/LlmOidcCallers.java) · [LlmCallerAccess](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmCallerAccess.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L388)
- Controlled fixtures — [Unit LlmOidcCallerContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/auth/LlmOidcCallerContractTest.java) · [HTTP LlmCallerAccessContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmCallerAccessContractTest.java)

### Q02

**Source network restrictions** · Unverified · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

Compare trusted proxy processing, IPv4 and IPv6 network matching and direct invocation denial. Successful discovery only shows alias visibility. It cannot authorize a call from another network path.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [client_ip.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/client_ip.rs) · [model_resolve.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/model_resolve.rs) · [model-ip-restriction test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/model-ip-restriction-e2e.test.ts) · [apikey-allowed-model-ids test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/apikey-allowed-model-ids-e2e.test.ts)
- Clever JVM — [LlmClientIp](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmClientIp.java) · [LlmModelNetworks](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmModelNetworks.java) · [LlmCallerAccess](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmCallerAccess.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L302)
- Controlled fixtures — [Unit LlmClientIpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmClientIpTest.java) · [HTTP LlmModelNetworksContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmModelNetworksContractTest.java)

### Q03

**Replica-wide rate limits** · Difference · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

AISIX has an optional shared Redis counter. Clever intentionally enforces RPM, conditional rate limits and concurrency per replica in both modes. Only database accounting shares TPM, daily tokens and monetary reservations. Sticky routing reduces split counts without guaranteeing a global cap.

**0.4.0 review · Retain design.** Preserve the intentional per-replica enforcement boundary. Size limits per serving replica and communicate the effect of rolling changes and failure.

- AISIX OSS — [redis.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-ratelimit/src/store/redis.rs) · [local.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-ratelimit/src/store/local.rs) · [ratelimit-cluster test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/ratelimit-cluster-e2e.test.ts)
- Clever JVM — [LlmLocalQuotaAdmission](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmLocalQuotaAdmission.java) · [LlmDatabaseAccounting](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmDatabaseAccounting.java) · [JdbcLlmQuotaStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmQuotaStore.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1132)
- Controlled fixtures — [Unit LlmReplicaQuotaAdmissionTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmReplicaQuotaAdmissionTest.java) · [DB LlmQuotaContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmQuotaContractTest.java)

### Q04

**Quota windows** · Difference · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

AISIX includes per-second, hourly and daily request fields and selectable window types. Clever uses fixed UTC minute windows for RPM and TPM and resets daily token limits at UTC midnight. Recalculate policy boundaries and peak bursts.

**0.4.0 review · Retain design.** Preserve the intentional per-replica enforcement boundary. Size limits per serving replica and communicate the effect of rolling changes and failure.

- AISIX OSS — [rate_limit.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/rate_limit.rs) · [window.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-ratelimit/src/window.rs) · [ratelimit-day-window test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/ratelimit-day-window-e2e.test.ts) · [ratelimit-sliding-window test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/ratelimit-sliding-window-e2e.test.ts)
- Clever JVM — [LlmLocalQuotaAdmission](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmLocalQuotaAdmission.java) · [JdbcLlmQuotaStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmQuotaStore.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1138)
- Controlled fixtures — [Unit LlmLocalQuotaAdmissionTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmLocalQuotaAdmissionTest.java) · [DB LlmQuotaContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmQuotaContractTest.java)

### Q05

**Quota ownership and order** · Unverified · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

Compare caller, alias, selected provider and per-member limits, including retry and denial ordering. In Clever all direct dimensions must have capacity and a repeated physical attempt consumes its own capacity.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [quota.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/quota.rs) · [limiter.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-ratelimit/src/limiter.rs) · [model-group-member-ratelimit test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/model-group-member-ratelimit-e2e.test.ts) · [team-member-ratelimit test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/team-member-ratelimit-e2e.test.ts) · [ratelimit-attempt-counting-1954 test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/ratelimit-attempt-counting-1954-e2e.test.ts)
- Clever JVM — [LlmLocalQuotaAdmission](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmLocalQuotaAdmission.java) · [JdbcLlmQuotaStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmQuotaStore.java) · [LlmQuotaPolicy](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmQuotaPolicy.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1122)
- Controlled fixtures — [DB LlmQuotaContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmQuotaContractTest.java) · [HTTP LlmConditionalQuotaHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmConditionalQuotaHttpTest.java)

### Q06

**Rate limit response metadata** · Unverified · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

Verify the HTTP error, scope, retry hint, reset and remaining counters on each surface. Distinguish a provider 429 from a quota rejection before dispatch and inspect successful Chat headers independently.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [quota.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/quota.rs) · [ratelimit-standard-headers test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/ratelimit-standard-headers-e2e.test.ts) · [ratelimit test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/ratelimit-e2e.test.ts)
- Clever JVM — [LlmRateLimitHeaders](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRateLimitHeaders.java) · [LlmQuotaStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmQuotaStore.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1138)
- Controlled fixtures — [DB LlmQuotaContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmQuotaContractTest.java) · [HTTP LlmConditionalQuotaHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmConditionalQuotaHttpTest.java) · [Runtime smoke_llm_quota.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_quota.py)

### Q07

**Configuration replacement and outage** · Unverified · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

AISIX reload and etcd recovery have different inputs from Clever's database-backed snapshots. Measure update visibility, stale grants, restart, bounded outage and recovery on each serving replica. A warm outage result cannot establish cold-start behavior.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [etcd_provider.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-etcd/src/etcd_provider.rs) · [snapshot_cache.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-etcd/src/snapshot_cache.rs) · [config-last-known-good test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/config-last-known-good-e2e.test.ts) · [etcd-compaction-resync test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/etcd-compaction-resync-e2e.test.ts) · [config-forward-compat test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/config-forward-compat-e2e.test.ts)
- Clever JVM — [JdbcLlmCompositeSnapshotLoader](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmCompositeSnapshotLoader.java) · [JdbcLlmRouteSnapshot](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmRouteSnapshot.java) · [LlmCallerAccess](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmCallerAccess.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L296)
- Controlled fixtures — [DB JdbcLlmCompositeSnapshotCrossDatabaseTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/persistence/jdbc/JdbcLlmCompositeSnapshotCrossDatabaseTest.java) · [Unit JdbcLlmRouteSnapshotTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/persistence/jdbc/JdbcLlmRouteSnapshotTest.java) · [HTTP LlmDatabaseOutageHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmDatabaseOutageHttpTest.java)

### Q08

**Caller and member identity updates** · Unverified · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

Compare principal changes during a request, verified token ownership, member removal, team isolation and the effect of changed claim rules. Auxiliary calls must retain authorized attribution.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [apikey.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/apikey.rs) · [user.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/user.rs) · [team.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/team.rs) · [claim-mapping test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/claim-mapping-e2e.test.ts) · [jwt-binding-updates test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/jwt-binding-updates-e2e.test.ts) · [usage-member-attribution test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/usage-member-attribution-e2e.test.ts)
- Clever JVM — [LlmCallerAccess](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmCallerAccess.java) · [LlmUsageIdentity](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/auth/LlmUsageIdentity.java) · [LlmOidcCallers](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/auth/LlmOidcCallers.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L410)
- Controlled fixtures — [Unit LlmSubjectIdentityPublicationTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmSubjectIdentityPublicationTest.java) · [Unit LlmMemberAccountRefreshTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmMemberAccountRefreshTest.java) · [HTTP LlmAttributionHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmAttributionHttpTest.java)

## Pricing, budget admission and settlement

### A01

**Price units and selectors** · Difference · P2 · [#429](https://github.com/funky-eyes/clever/issues/429) · [#446](https://github.com/funky-eyes/clever/issues/446)

AISIX pricing documents carry input and output rates per thousand tokens. Clever registers currency and input, cached input and output prices per million against a provider and model. Convert rates explicitly and verify cached reads and writes.

**0.4.0 review · Retain design.** Keep explicit prices and monetary reservations. Convert units and currencies deliberately, then reconcile pending and settled amounts on a representative ledger.

- AISIX OSS — [pricing.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/pricing.rs) · [model.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/model.rs) · [global-pricing test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/global-pricing-e2e.test.ts) · [cost-attribution-tags test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cost-attribution-tags-e2e.test.ts)
- Clever JVM — [LlmPriceSnapshot](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmPriceSnapshot.java) · [LlmSpendStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSpendStore.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L187)
- Controlled fixtures — [Unit LlmLocalBillingAccuracyTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmLocalBillingAccuracyTest.java) · [HTTP LlmSpendRoutingHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmSpendRoutingHttpTest.java)

### A02

**Budget policy source** · Difference · P2 · [#429](https://github.com/funky-eyes/clever/issues/429) · [#446](https://github.com/funky-eyes/clever/issues/446)

**[Later evidence](evidence.md)**

- [PR 545 · LlmJdbcModule.java](https://github.com/funky-eyes/clever/blob/c38455f079fbaef7844666ad6f1c76140ad1c428/core/src/main/java/icu/funkye/clever/persistence/LlmJdbcModule.java) LLM migration 51 adopts existing pending and settled quotes. Balances are reconstructed on demand. Retire every older writer before migration and verify the legacy ledger separately.
- [PR 545 · JdbcLlmBudgetBalances.java](https://github.com/funky-eyes/clever/blob/c38455f079fbaef7844666ad6f1c76140ad1c428/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmBudgetBalances.java) Database admission uses transactional balances keyed by team and scope. Matching policy version, currency and window allow a warm lookup. The spend ledger remains the recovery source. Local rate limits are unchanged.

**Pinned comparison**

AISIX enforces published exhaustion marks with a delivery-failure policy. Clever evaluates configured monetary caps and provisional holds locally or against the primary database. Rebuild the admission and delivery policy for the selected topology.

**0.4.0 review · Retain design.** Keep explicit prices and monetary reservations. Convert units and currencies deliberately, then reconcile pending and settled amounts on a representative ledger.

- AISIX OSS — [budget.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/budget.rs) · [budget.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/budget.rs) · [budget-documents test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/budget-documents-e2e.test.ts) · [budget-strict-mode test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/budget-strict-mode-e2e.test.ts)
- Clever JVM — [LlmLocalBudgetAdmission](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmLocalBudgetAdmission.java) · [LlmDatabaseAccounting](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmDatabaseAccounting.java) · [JdbcLlmSpendStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmSpendStore.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L187)
- Controlled fixtures — [Unit LlmLocalBudgetAdmissionTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmLocalBudgetAdmissionTest.java) · [DB JdbcLlmBudgetSnapshotTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/persistence/jdbc/JdbcLlmBudgetSnapshotTest.java)

### A03

**Calendar period and reset** · Unverified · P2 · [#429](https://github.com/funky-eyes/clever/issues/429)

**[Later evidence](evidence.md)**

- [PR 545 · LlmJdbcModule.java](https://github.com/funky-eyes/clever/blob/c38455f079fbaef7844666ad6f1c76140ad1c428/core/src/main/java/icu/funkye/clever/persistence/LlmJdbcModule.java) LLM migration 51 adopts existing pending and settled quotes. Balances are reconstructed on demand. Retire every older writer before migration and verify the legacy ledger separately.
- [PR 545 · JdbcLlmBudgetBalances.java](https://github.com/funky-eyes/clever/blob/c38455f079fbaef7844666ad6f1c76140ad1c428/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmBudgetBalances.java) Database admission uses transactional balances keyed by team and scope. Matching policy version, currency and window allow a warm lookup. The spend ledger remains the recovery source. Local rate limits are unchanged.

**Pinned comparison**

Compare day, week, month and quarter boundaries in the chosen IANA timezone. Test UTC crossover, daylight-saving transitions, clock changes and a previously exhausted period. A shared label does not establish an equal reset instant.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [budget.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/budget.rs) · [budget-quarterly test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/budget-quarterly-e2e.test.ts) · [budget-timezone test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/budget-timezone-e2e.test.ts)
- Clever JVM — [LlmSpendStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSpendStore.java) · [LlmLocalBudgetAdmission](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmLocalBudgetAdmission.java) · [JdbcLlmSpendStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmSpendStore.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L187)
- Controlled fixtures — [Unit LlmBudgetPeriodTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmBudgetPeriodTest.java) · [Unit LlmBudgetPublicationTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmBudgetPublicationTest.java) · [DB JdbcLlmBudgetSnapshotTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/persistence/jdbc/JdbcLlmBudgetSnapshotTest.java)

### A04

**Member balances** · Difference · P2 · [#429](https://github.com/funky-eyes/clever/issues/429) · [#449](https://github.com/funky-eyes/clever/issues/449)

AISIX stores exhausted-member marks and a shared mark can override them. Clever uses a team-member policy with independent balances for verified local owners. Multiple keys of one member share a balance within that team.

**0.4.0 review · Retain design.** Preserve member balances across keys of the same verified team member. Confirm that unrelated members and teams retain separate limits.

- AISIX OSS — [budget.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/budget.rs) · [user.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/user.rs) · [budget-quarterly test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/budget-quarterly-e2e.test.ts) · [usage-member-attribution test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/usage-member-attribution-e2e.test.ts)
- Clever JVM — [LlmSpendStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSpendStore.java) · [LlmLocalBudgetAdmission](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmLocalBudgetAdmission.java) · [JdbcLlmSpendStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmSpendStore.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L240)
- Controlled fixtures — [Unit LlmMemberBudgetIsolationTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmMemberBudgetIsolationTest.java) · [DB LlmMemberBudgetJdbcIntegrationTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmMemberBudgetJdbcIntegrationTest.java)

### A05

**Conditional selectors and nested groups** · Difference · P2 · [#429](https://github.com/funky-eyes/clever/issues/429) · [#449](https://github.com/funky-eyes/clever/issues/449)

**[Later evidence](evidence.md)**

- [PR 545 · LlmJdbcModule.java](https://github.com/funky-eyes/clever/blob/c38455f079fbaef7844666ad6f1c76140ad1c428/core/src/main/java/icu/funkye/clever/persistence/LlmJdbcModule.java) LLM migration 51 adopts existing pending and settled quotes. Balances are reconstructed on demand. Retire every older writer before migration and verify the legacy ledger separately.
- [PR 545 · JdbcLlmBudgetBalances.java](https://github.com/funky-eyes/clever/blob/c38455f079fbaef7844666ad6f1c76140ad1c428/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmBudgetBalances.java) Database admission uses transactional balances keyed by team and scope. Matching policy version, currency and window allow a warm lookup. The spend ledger remains the recovery source. Local rate limits are unchanged.

**Pinned comparison**

AISIX can match a tag on the target, the requested model or an intermediate group. Clever checks the authorized alias and selected target. Translate each group-level condition and re-evaluate the combined policy on retry.

**0.4.0 review · Retain design.** Translate nested selector rules to the authorized alias and each eligible target. Check every fallback because the applicable cap can change.

- AISIX OSS — [budget.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/budget.rs) · [tags.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/tags.rs) · [budget-conditional test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/budget-conditional-e2e.test.ts)
- Clever JVM — [JdbcLlmConditionalBudgets](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmConditionalBudgets.java) · [LlmBudgetTags](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmBudgetTags.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L270)
- Controlled fixtures — [Unit LlmBudgetTagMatchingTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmBudgetTagMatchingTest.java) · [HTTP LlmSpendRoutingHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmSpendRoutingHttpTest.java)

### A06

**Account and provider tags** · Difference · P2 · [#429](https://github.com/funky-eyes/clever/issues/429) · [#449](https://github.com/funky-eyes/clever/issues/449)

An AISIX provider key is the credential. Clever distinguishes provider registration tags from credential-account tags. Use the account selector when a cap depends on which credential is serving the attempt.

**0.4.0 review · Retain design.** Preserve separate provider and account selectors. Exercise an account switch within one provider to verify the desired cap.

- AISIX OSS — [budget.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/budget.rs) · [provider_key.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/provider_key.rs) · [resource-tags test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/resource-tags-e2e.test.ts) · [budget-conditional test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/budget-conditional-e2e.test.ts)
- Clever JVM — [JdbcLlmBudgetTags](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmBudgetTags.java) · [LlmBudgetTags](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmBudgetTags.java) · [LlmProviderAccountStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmProviderAccountStore.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L250)
- Controlled fixtures — [Unit LlmBudgetTagMatchingTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmBudgetTagMatchingTest.java) · [DB LlmProviderAccountStoreContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmProviderAccountStoreContractTest.java)

### A07

**Provider exclusions before fallback** · Unverified · P2 · [#429](https://github.com/funky-eyes/clever/issues/429) · [#449](https://github.com/funky-eyes/clever/issues/449)

Compare a caller-wide cap with exhaustion of one eligible target. Check fallback ordering, account changes, all-target denial, simultaneous consumption and the authoritative admission result immediately before dispatch.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [budget.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/budget.rs) · [routing.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/routing.rs) · [budget-conditional test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/budget-conditional-e2e.test.ts) · [cost-aware-routing test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cost-aware-routing-e2e.test.ts)
- Clever JVM — [LlmTargetBudgetDenials](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmTargetBudgetDenials.java) · [LlmTargetSelection](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmTargetSelection.java) · [JdbcLlmSpendStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmSpendStore.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L270)
- Controlled fixtures — [Unit LlmTargetBudgetDenialsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmTargetBudgetDenialsTest.java) · [HTTP LlmSpendRoutingHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmSpendRoutingHttpTest.java)

### A08

**Alerts, warning and blocking** · Unverified · P2 · [#429](https://github.com/funky-eyes/clever/issues/429) · [#446](https://github.com/funky-eyes/clever/issues/446)

Clever supports threshold events, warning and blocking behavior and optional delivery. Verify the event key, repeated settlement, window reset and webhook failure. A block threshold and an alert have different external effects.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [budget.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/budget.rs) · [budget.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/budget.rs) · [budget-documents test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/budget-documents-e2e.test.ts)
- Clever JVM — [LlmBudgetNotifier](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmBudgetNotifier.java) · [JdbcLlmBudgetAlerts](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmBudgetAlerts.java) · [LlmSpendStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSpendStore.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L230)
- Controlled fixtures — [DB LlmUsageContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmUsageContractTest.java) · [HTTP LlmSpendRoutingHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmSpendRoutingHttpTest.java)

### A09

**Hold and terminal settlement** · Unverified · P2 · [#429](https://github.com/funky-eyes/clever/issues/429) · [#446](https://github.com/funky-eyes/clever/issues/446)

**[Later evidence](evidence.md)**

- [PR 545 · LlmJdbcModule.java](https://github.com/funky-eyes/clever/blob/c38455f079fbaef7844666ad6f1c76140ad1c428/core/src/main/java/icu/funkye/clever/persistence/LlmJdbcModule.java) LLM migration 51 adopts existing pending and settled quotes. Balances are reconstructed on demand. Retire every older writer before migration and verify the legacy ledger separately.
- [PR 545 · JdbcLlmBudgetBalances.java](https://github.com/funky-eyes/clever/blob/c38455f079fbaef7844666ad6f1c76140ad1c428/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmBudgetBalances.java) Database admission uses transactional balances keyed by team and scope. Matching policy version, currency and window allow a warm lookup. The spend ledger remains the recovery source. Local rate limits are unchanged.
- [PR 545 · JdbcLlmAccountingConcurrencyTest.java](https://github.com/funky-eyes/clever/blob/c38455f079fbaef7844666ad6f1c76140ad1c428/core/src/test/java/icu/funkye/clever/persistence/jdbc/JdbcLlmAccountingConcurrencyTest.java) Check cold caller admission, warm balance reconciliation, concurrent holds, interrupted rebuilds and policy changes across the registered database fixtures. Database correctness cannot establish a production latency bound.

**Pinned comparison**

Reconcile each request and attempt through admission, denial, release and terminal settlement. Check an explicit provider 429, a connection failure, missing usage, expired pending holds and duplicate callbacks without charging the request twice.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [quota.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/quota.rs) · [budget.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/budget.rs) · [retried-attempt-usage-1136 test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/retried-attempt-usage-1136-e2e.test.ts) · [ratelimit-attempt-counting-1954 test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/ratelimit-attempt-counting-1954-e2e.test.ts)
- Clever JVM — [LlmAccountingAttempt](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmAccountingAttempt.java) · [LlmDatabaseAccounting](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmDatabaseAccounting.java) · [LlmLocalAccounting](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmLocalAccounting.java) · [JdbcLlmUsageStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmUsageStore.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-accounting-strategies.md)
- Controlled fixtures — [Unit LlmAccountingLifecycleTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmAccountingLifecycleTest.java) · [Unit LlmBillingAdmissionTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmBillingAdmissionTest.java) · [DB JdbcLlmAccountingConcurrencyTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/persistence/jdbc/JdbcLlmAccountingConcurrencyTest.java)

### A10

**Journal delivery and replay** · Unverified · P2 · [#429](https://github.com/funky-eyes/clever/issues/429) · [#446](https://github.com/funky-eyes/clever/issues/446)

Verify delayed delivery, queue pressure, restart recovery, journal limits and the policy for uncertain spend. Account separately for a crash before durable delivery in local mode and a database-backed pending attempt.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [usage_delivery.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/usage_delivery.rs) · [pipeline.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/pipeline.rs) · [budget-strict-mode test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/budget-strict-mode-e2e.test.ts) · [log-sink-backpressure test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/log-sink-backpressure-e2e.test.ts)
- Clever JVM — [LlmUsageJournal](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmUsageJournal.java) · [LlmUsageWriteQueue](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmUsageWriteQueue.java) · [LlmBillingHealth](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmBillingHealth.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L199)
- Controlled fixtures — [Unit LlmUsageJournalTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmUsageJournalTest.java) · [Unit LlmUsageWriteQueueTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmUsageWriteQueueTest.java) · [Unit LlmBillingHealthTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmBillingHealthTest.java)

### A11

**Concurrent admission and ledger growth** · Unverified · P2 · [#429](https://github.com/funky-eyes/clever/issues/429)

**[Later evidence](evidence.md)**

- [PR 545 · LlmJdbcModule.java](https://github.com/funky-eyes/clever/blob/c38455f079fbaef7844666ad6f1c76140ad1c428/core/src/main/java/icu/funkye/clever/persistence/LlmJdbcModule.java) LLM migration 51 adopts existing pending and settled quotes. Balances are reconstructed on demand. Retire every older writer before migration and verify the legacy ledger separately.
- [PR 545 · JdbcLlmBudgetBalances.java](https://github.com/funky-eyes/clever/blob/c38455f079fbaef7844666ad6f1c76140ad1c428/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmBudgetBalances.java) Database admission uses transactional balances keyed by team and scope. Matching policy version, currency and window allow a warm lookup. The spend ledger remains the recovery source. Local rate limits are unchanged.
- [PR 545 · JdbcLlmAccountingConcurrencyTest.java](https://github.com/funky-eyes/clever/blob/c38455f079fbaef7844666ad6f1c76140ad1c428/core/src/test/java/icu/funkye/clever/persistence/jdbc/JdbcLlmAccountingConcurrencyTest.java) Check cold caller admission, warm balance reconciliation, concurrent holds, interrupted rebuilds and policy changes across the registered database fixtures. Database correctness cannot establish a production latency bound.

**Pinned comparison**

Reconcile independent caller or alias reservations and shared budget serialization. Report throughput and tail latency separately as ledger size and contention increase. Source checks and earlier controlled benchmarks do not establish candidate or production performance.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [budget.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/budget.rs) · [quota.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/quota.rs) · [limiter.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-ratelimit/src/limiter.rs) · [ratelimit-cluster test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/ratelimit-cluster-e2e.test.ts)
- Clever JVM — [JdbcLlmUsageStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmUsageStore.java) · [JdbcLlmQuotaStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmQuotaStore.java) · [JdbcLlmSpendStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmSpendStore.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-replica-contract.md)
- Controlled fixtures — [DB JdbcLlmAccountingConcurrencyTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/persistence/jdbc/JdbcLlmAccountingConcurrencyTest.java) · [DB LlmQuotaContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmQuotaContractTest.java) · [DB LlmUsageContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmUsageContractTest.java)

### A12

**Billed media duration** · Unverified · P2 · [#446](https://github.com/funky-eyes/clever/issues/446) · [#429](https://github.com/funky-eyes/clever/issues/429)

Clever's Fun-ASR pricing uses a duration rate and an admission hold. Compare provider duration corrections, missing values and failure states apart from inference tokens. Keep uploaded audio and WebSocket task measurements separate.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [audio.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/audio.rs) · [fun_asr.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/realtime/fun_asr.rs) · [audio-duration-cost-basis test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/audio-duration-cost-basis-e2e.test.ts) · [fun-asr test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/fun-asr-e2e.test.ts)
- Clever JVM — [LlmFunAsr](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmFunAsr.java) · [LlmPriceSnapshot](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmPriceSnapshot.java) · [LlmUsageAttempt](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmUsageAttempt.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L187)
- Controlled fixtures — [WebSocket LlmRealtimeContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRealtimeContractTest.java) · [Unit LlmLocalBillingAccuracyTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmLocalBillingAccuracyTest.java)

## Telemetry, retention and release evidence

### L01

**Request and attempt keys** · Unverified · P2 · [#446](https://github.com/funky-eyes/clever/issues/446)

Match gateway correlation, caller-supplied request IDs, generated IDs and attempt numbers. Check a retry, a pre-dispatch denial, a cached response and an internal probe before joining logs across systems.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [request_id.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/request_id.rs) · [usage_attr.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/usage_attr.rs) · [usage.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/usage.rs) · [request-id-header test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/request-id-header-e2e.test.ts) · [request-id-uuid test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/request-id-uuid-e2e.test.ts) · [usage-event-every-request test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/usage-event-every-request-e2e.test.ts) · [usage-event-attribution-1317 test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/usage-event-attribution-1317-e2e.test.ts)
- Clever JVM — [LlmUsageAttempt](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmUsageAttempt.java) · [LlmUsageEventCodec](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmUsageEventCodec.java) · [LlmRequestExplanation](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRequestExplanation.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1098)
- Controlled fixtures — [Unit LlmUsageEventCodecTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmUsageEventCodecTest.java) · [HTTP LlmAttributionHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmAttributionHttpTest.java) · [Unit LlmAttemptDiagnosticsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmAttemptDiagnosticsTest.java)

### L02

**Duration and streaming metric labels** · Unverified · P2 · [#446](https://github.com/funky-eyes/clever/issues/446)

Compare first content, upstream latency, end-to-end duration and guardrail holdback. Confirm the absence of a fabricated upstream sample on a request that never dispatched. Align unit, series labels and histogram boundaries.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [metrics.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/metrics.rs) · [metric_labels.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/metric_labels.rs) · [request_metrics.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/request_metrics.rs) · [latency-upstream-downstream test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/latency-upstream-downstream-e2e.test.ts) · [latency-histograms test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/latency-histograms-e2e.test.ts) · [request-e2e-latency-side test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/request-e2e-latency-side-e2e.test.ts) · [nondispatched-upstream-latency test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/nondispatched-upstream-latency-e2e.test.ts)
- Clever JVM — [PlatformRuntimeMetrics](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/observability/PlatformRuntimeMetrics.java) · [LatencySummary](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/observability/LatencySummary.java) · [LlmUsageAttempt](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmUsageAttempt.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1098)
- Controlled fixtures — [Unit PlatformRuntimeMetricsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/observability/PlatformRuntimeMetricsTest.java) · [Unit LatencySummaryTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/observability/LatencySummaryTest.java) · [Unit LlmAttemptDiagnosticsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmAttemptDiagnosticsTest.java)

### L03

**Prometheus collection under load** · Unverified · P2 · [#446](https://github.com/funky-eyes/clever/issues/446)

Check concurrent scrapes, cardinality limits, model alias labels, overflow and process resets. Verify counted requests and attempts against the same input set before comparing distributions.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [prometheus.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/prometheus.rs) · [scrape.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/scrape.rs) · [prometheus-metrics test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/prometheus-metrics-e2e.test.ts) · [metrics-concurrent-scrapes test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/metrics-concurrent-scrapes-e2e.test.ts) · [metrics-histogram-buckets test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/metrics-histogram-buckets-e2e.test.ts) · [metric-cardinality-model-label test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/metric-cardinality-model-label-e2e.test.ts)
- Clever JVM — [PlatformRuntimeMetrics](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/observability/PlatformRuntimeMetrics.java) · [LatencySummary](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/observability/LatencySummary.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1075)
- Controlled fixtures — [Unit PlatformRuntimeMetricsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/observability/PlatformRuntimeMetricsTest.java) · [Unit LatencySummaryTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/observability/LatencySummaryTest.java)

### L04

**Content capture and access records** · Unverified · P2 · [#446](https://github.com/funky-eyes/clever/issues/446)

Map the allowed fields per destination and operator. Exercise masked data, byte counts, denied calls, binary inputs and an exporter failure. Validate metadata and omissions before permitting any expanded capture.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [access_log.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/access_log.rs) · [record.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/record.rs) · [access-log-auth-denial test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/access-log-auth-denial-e2e.test.ts) · [access-log-body-bytes test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/access-log-body-bytes-e2e.test.ts) · [access-log-token-columns test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/access-log-token-columns-e2e.test.ts) · [sls-content-capture-masked test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/sls-content-capture-masked-e2e.test.ts) · [content-capture-base64-media test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/content-capture-base64-media-e2e.test.ts)
- Clever JVM — [DataPlaneAuditService](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/audit/DataPlaneAuditService.java) · [LlmUsageAttribution](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmUsageAttribution.java) · [LlmSlsUsageExporter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSlsUsageExporter.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-attribution-export.md)
- Controlled fixtures — [Unit DataPlaneAuditServiceTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/audit/DataPlaneAuditServiceTest.java) · [HTTP LlmSecurityAuditHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmSecurityAuditHttpTest.java) · [Unit LlmSlsUsageExporterTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmSlsUsageExporterTest.java)

### L05

**Amazon S3 and compatible stores** · Unverified · P2 · [#446](https://github.com/funky-eyes/clever/issues/446)

**[Later evidence](evidence.md)**

- [PR 548 · LlmUsageObjectRetryTest.java](https://github.com/funky-eyes/clever/blob/b56005215f309e6c7922048349674cadb882ea2f/core/src/test/java/icu/funkye/clever/llm/LlmUsageObjectRetryTest.java) The controlled receiver checks create-only retries with the original key and body, request signing, deadline exhaustion and event counters. Datadog and SLS retain their existing delivery rules. A failed upload does not rerun inference or modify the ledger.
- [PR 548 · LlmAwsIdentityTest.java](https://github.com/funky-eyes/clever/blob/a33fa9dcaf76f191d038fdacd1f1eb0d5e121a32/core/src/test/java/icu/funkye/clever/llm/LlmAwsIdentityTest.java) Native S3 can select a bounded workload identity source. Fixtures exercise projected token renewal, regional STS, task and pod identities and IMDSv2. Verify actual trust policy, region and object permissions separately.

**Pinned comparison**

Compare service origin, bucket addressing, object key partition, compression, metadata and region. Clever has separate native and path-style profiles. Test controlled endpoint refusal and retry, then verify a real write and read only with authorization.

**0.4.0 review · Environment check.** Exercise a controlled contract first. Real service compatibility remains open until the named account and deployment are authorized and tested.

- AISIX OSS — [object_store.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/object_store.rs) · [observability_exporter.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/observability_exporter.rs) · [exporter-endpoint-userinfo test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/exporter-endpoint-userinfo-e2e.test.ts) · [exporter-error-redaction test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/exporter-error-redaction-e2e.test.ts)
- Clever JVM — [LlmS3UsageExporter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmS3UsageExporter.java) · [LlmObjectUsageExporter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmObjectUsageExporter.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1049)
- Controlled fixtures — [Unit LlmS3UsageExporterTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmS3UsageExporterTest.java) · [Unit LlmObjectUsageExporterTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmObjectUsageExporterTest.java)

### L06

**Google and Azure object writes** · Unverified · P2 · [#446](https://github.com/funky-eyes/clever/issues/446)

**[Later evidence](evidence.md)**

- [PR 548 · LlmUsageObjectRetryTest.java](https://github.com/funky-eyes/clever/blob/b56005215f309e6c7922048349674cadb882ea2f/core/src/test/java/icu/funkye/clever/llm/LlmUsageObjectRetryTest.java) The controlled receiver checks create-only retries with the original key and body, request signing, deadline exhaustion and event counters. Datadog and SLS retain their existing delivery rules. A failed upload does not rerun inference or modify the ledger.
- [PR 548 · LlmCloudIdentityTest.java](https://github.com/funky-eyes/clever/blob/b56005215f309e6c7922048349674cadb882ea2f/core/src/test/java/icu/funkye/clever/llm/LlmCloudIdentityTest.java) Native GCS can obtain a metadata token in the shared upload budget. Fixtures reject custom origins with cloud identity, mixed credentials and unusable metadata. Azure and custom endpoint credentials remain separate. No live cloud identity was tested.

**Pinned comparison**

Compare Google token exchange, Azure account key behavior, path handling, expiry and upload response validation. A transport fixture cannot establish real storage permissions or object durability.

**0.4.0 review · Environment check.** Exercise a controlled contract first. Real service compatibility remains open until the named account and deployment are authorized and tested.

- AISIX OSS — [object_store.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/object_store.rs) · [observability_exporter.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/observability_exporter.rs) · [exporter-plain-http-endpoint test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/exporter-plain-http-endpoint-e2e.test.ts)
- Clever JVM — [LlmObjectUsageExporter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmObjectUsageExporter.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1059)
- Controlled fixtures — [Unit LlmObjectUsageExporterTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmObjectUsageExporterTest.java)

### L07

**Delivery worker and loss accounting** · Unverified · P2 · [#446](https://github.com/funky-eyes/clever/issues/446)

**[Later evidence](evidence.md)**

- [PR 548 · LlmUsageObjectFormat.java](https://github.com/funky-eyes/clever/blob/a33fa9dcaf76f191d038fdacd1f1eb0d5e121a32/core/src/main/java/icu/funkye/clever/llm/LlmUsageObjectFormat.java) Object delivery can retry HTTP 429, 500, 502, 503 or 504 at most twice within the original two-second budget. The default is no retry. An ambiguous Retry-After or unconfirmed write still needs operator reconciliation.
- [PR 548 · LlmUsageObjectRetryTest.java](https://github.com/funky-eyes/clever/blob/b56005215f309e6c7922048349674cadb882ea2f/core/src/test/java/icu/funkye/clever/llm/LlmUsageObjectRetryTest.java) The controlled receiver checks create-only retries with the original key and body, request signing, deadline exhaustion and event counters. Datadog and SLS retain their existing delivery rules. A failed upload does not rerun inference or modify the ledger.

**Pinned comparison**

Clever separates destination queues, reads bounded batches after terminal JDBC settlement and makes one send per batch. Compare backpressure, retry budgets, visible loss counters, concurrent close and one sink failing while another succeeds.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [usage_delivery.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/usage_delivery.rs) · [pipeline.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/pipeline.rs) · [manager.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/manager.rs) · [log-sink-backpressure test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/log-sink-backpressure-e2e.test.ts) · [exporter-pipeline-reap-954 test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/exporter-pipeline-reap-954-e2e.test.ts) · [drain-observability test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/drain-observability-e2e.test.ts)
- Clever JVM — [LlmUsageExportWorker](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmUsageExportWorker.java) · [LlmUsageEventPublisher](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmUsageEventPublisher.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1075)
- Controlled fixtures — [HTTP LlmDatadogUsageExporterTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmDatadogUsageExporterTest.java) · [Unit LlmSlsUsageExporterTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmSlsUsageExporterTest.java) · [Unit LlmObjectUsageExporterTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmObjectUsageExporterTest.java)

### L08

**GenAI trace shape and stream diagnostics** · Unverified · P2 · [#446](https://github.com/funky-eyes/clever/issues/446)

Compare trace hierarchy, requested and selected model, terminal status, stream tails, sampling and content omission. Verify a flush or interrupted shutdown does not silently count delivered records twice.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [genai.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/genai.rs) · [trace.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/trace.rs) · [sse_diagnostics.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sse_diagnostics.rs) · [otlp-genai-semconv test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/otlp-genai-semconv-e2e.test.ts) · [otlp-knobs test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/otlp-knobs-e2e.test.ts) · [otlp-requested-model-id test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/otlp-requested-model-id-e2e.test.ts) · [sse-exporter-diagnostics test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/sse-exporter-diagnostics-e2e.test.ts)
- Clever JVM — [OtlpHttpTraceExporter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/observability/OtlpHttpTraceExporter.java) · [LlmSseSummary](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSseSummary.java) · [TelemetrySettings](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/observability/TelemetrySettings.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-sse-diagnostics.md)
- Controlled fixtures — [Unit OtlpHttpTraceExporterTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/observability/OtlpHttpTraceExporterTest.java) · [Unit LlmAttemptDiagnosticsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmAttemptDiagnosticsTest.java)

### L09

**Repeatable coverage and metrics** · Unverified · P1 · [#464](https://github.com/funky-eyes/clever/issues/464)

**[Later evidence](evidence.md)**

- [PR 544 · ReplicaToolCircuitBreakerStore.java](https://github.com/funky-eyes/clever/blob/61b2aada0d45beb8390ccaf380bfbb8a1274f945/core/src/main/java/icu/funkye/clever/governance/ReplicaToolCircuitBreakerStore.java) The PR JaCoCo report covered line 82 while the main report missed it. Retest the relevant race separately before claiming repeatable line coverage.
- [PR 544 · JdbcLlmUsageStore.java](https://github.com/funky-eyes/clever/blob/ef7f00a912295da02b94213aec02be77ee756709/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmUsageStore.java) The main JaCoCo report covered lines 919–921 while the PR report missed them. The source tree was unchanged. Three gained lines and one lost line explain the net increase of two. Both workflows passed and branch-level outcomes also varied.
- [PR 545 · LlmHeadroomContinuationHttpTest.java](https://github.com/funky-eyes/clever/blob/6a4f8d5078def73494b8d8a20c56f00a03323a0e/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java) The stream fixture now awaits asynchronous settlement before checking all four provider attempts. This is a test synchronization change. The real compression service remains unverified.
- [PR 546 · ApplicationRoutes.java](https://github.com/funky-eyes/clever/blob/af2592a8dfd1b3527be89cc75290091d79c64d8f/core/src/main/java/icu/funkye/clever/ApplicationRoutes.java) The PR JaCoCo report covered lines 643 and 644. The merge run on the same tree missed both lines. Keep the coverage comparison separate from provider acceptance.
- [PR 546 · ReplicaToolCircuitBreakerStore.java](https://github.com/funky-eyes/clever/blob/af2592a8dfd1b3527be89cc75290091d79c64d8f/core/src/main/java/icu/funkye/clever/governance/ReplicaToolCircuitBreakerStore.java) Line 82 was covered only in the PR run, repeating the difference seen on PR 544. Equivalent repository totals cannot establish line-by-line stability.
- [PR 547 · ReplicaToolCircuitBreakerStoreTest.java](https://github.com/funky-eyes/clever/blob/04cc6ef59a6146607b0be6e23ed96bb2c8720024/core/src/test/java/icu/funkye/clever/governance/ReplicaToolCircuitBreakerStoreTest.java) The race fixture checks that each cooldown admits exactly one half-open probe and publishes the outcome. Repeatability requires comparison of actual CI line and branch records from the same tree.
- [PR 547 · LlmUsageJournal.java](https://github.com/funky-eyes/clever/blob/2818605984e0c0e33dbdc17f7c07aafb6bc5ac41/core/src/main/java/icu/funkye/clever/llm/LlmUsageJournal.java) All eleven watched lines were covered on both runs and neither report covered an extra source line. Branch differences remained, including at LlmUsageJournal line 204. Compare individual branches and instructions before claiming deterministic coverage.
- [PR 549 · ApplicationRoutesSnapshotTest.java](https://github.com/funky-eyes/clever/blob/efb2d265efc6d69bc3ca4c89996b6e82d63a8079/core/src/test/java/icu/funkye/clever/ApplicationRoutesSnapshotTest.java) The prompt-specific OIDC regression isolates verification while the snapshot generation changes. Repeat with fresh JVMs and compare the resulting line and branch reports on the same source tree.
- [PR 549 · ApplicationRoutesSnapshotTest.java](https://github.com/funky-eyes/clever/blob/4e431c9ba59579dc2909721efdd7c322e862158d/core/src/test/java/icu/funkye/clever/ApplicationRoutesSnapshotTest.java) The fixture coordinates an OIDC verification and snapshot publication. Compare exact PR and merge trees with per-line coverage before interpreting any branch-count changes. No real identity provider is implied.
- [PR 550 · LlmLocalJobStoreTest.java](https://github.com/funky-eyes/clever/blob/97d6919e28684161086a2a23c66cfd02f99650a9/core/src/test/java/icu/funkye/clever/llm/LlmLocalJobStoreTest.java) Run the terminal update during the simulated outage and keep the reservation unavailable until recovery. Observe application state and retry behavior separately from the H2 server lifecycle.
- [PR 550 · ReplicaGovernanceScopeTest.java](https://github.com/funky-eyes/clever/blob/97d6919e28684161086a2a23c66cfd02f99650a9/core/src/test/java/icu/funkye/clever/governance/ReplicaGovernanceScopeTest.java) Reproduce concurrent scope creation, identity and probe limits with deterministic interleavings. These are regression checks for coverage repeatability, outside the LLM provider comparison.
- [PR 550 · LlmLocalJobStoreTest.java](https://github.com/funky-eyes/clever/blob/e0e7fab8e7f28267e945fbda768fa364eac9374f/core/src/test/java/icu/funkye/clever/llm/LlmLocalJobStoreTest.java) The worker must reach an actual failed terminal update while the database is unavailable. This isolated store case and the HTTP outage fixture use different failure modes. Neither proves recovery under arbitrary outages.
- [PR 550 · ReplicaGovernanceScopeTest.java](https://github.com/funky-eyes/clever/blob/e0e7fab8e7f28267e945fbda768fa364eac9374f/core/src/test/java/icu/funkye/clever/governance/ReplicaGovernanceScopeTest.java) Compare line and branch counts on this exact tree. A deterministic scope test cannot establish stability of unrelated workers or database shutdowns.

**Pinned comparison**

Release validation needs repeated runs on the same Clever source tree. Compare executable lines and branch coverage, race-sensitive telemetry paths and shutdown outcomes. This gate measures test stability independently of AISIX runtime parity.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [metrics.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/metrics.rs) · [otlp_http_sink.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/otlp_http_sink.rs) · [metrics-concurrent-scrapes test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/metrics-concurrent-scrapes-e2e.test.ts) · [drain-observability test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/drain-observability-e2e.test.ts)
- Clever JVM — [BoundedSnapshot](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/snapshot/BoundedSnapshot.java) · [DataPlaneAuditService](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/audit/DataPlaneAuditService.java) · [LatencySummary](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/observability/LatencySummary.java) · [OtlpHttpTraceExporter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/observability/OtlpHttpTraceExporter.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-aisix-parity.md)
- Controlled fixtures — [Unit BoundedSnapshotTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/snapshot/BoundedSnapshotTest.java) · [Unit DataPlaneAuditServiceTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/audit/DataPlaneAuditServiceTest.java) · [Unit LatencySummaryTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/observability/LatencySummaryTest.java) · [Unit OtlpHttpTraceExporterTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/observability/OtlpHttpTraceExporterTest.java)

### L10

**Matched benchmark payloads** · Unverified · P2 · [#438](https://github.com/funky-eyes/clever/issues/438)

The historical comparison concerns two Clever revisions. The original JARs are unavailable. Rebuild each selected revision once, record new digests and run both orders with identical load, databases, waits, profiles and reconciled counts. Original-binary replay remains unverified.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [chat.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs) · [quota.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/quota.rs) · [latency-upstream-downstream test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/latency-upstream-downstream-e2e.test.ts) · [request-e2e-latency-side test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/request-e2e-latency-side-e2e.test.ts)
- Clever JVM — [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [JdbcLlmUsageStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmUsageStore.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-replica-contract.md)
- Controlled fixtures — [DB JdbcLlmAccountingConcurrencyTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/persistence/jdbc/JdbcLlmAccountingConcurrencyTest.java) · [DB LlmUsageContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmUsageContractTest.java)

### L11

**Frozen JVM installation** · Unverified · P1 · [#448](https://github.com/funky-eyes/clever/issues/448)

Freeze one JVM installation and record its source tree and exact payload digests. Repeat applicable controlled protocol, permissions, replica, storage and recovery checks on that installation, including crash recovery and isolated MySQL restore. Routine CI does not establish candidate acceptance.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [lib.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs) · [cross-provider-matrix test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cross-provider-matrix-e2e.test.ts) · [config-last-known-good test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/config-last-known-good-e2e.test.ts)
- Clever JVM — [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [LlmCallerAccess](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmCallerAccess.java) · [JdbcLlmUsageStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmUsageStore.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/release-candidate.md)
- Controlled fixtures — [HTTP LlmDatabaseOutageHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmDatabaseOutageHttpTest.java) · [DB JdbcLlmCompositeSnapshotCrossDatabaseTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/persistence/jdbc/JdbcLlmCompositeSnapshotCrossDatabaseTest.java) · [SDK or smoke smoke_llm_openai_sdk.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_openai_sdk.py) · [SDK or smoke smoke_llm_gemini.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_gemini.py)
