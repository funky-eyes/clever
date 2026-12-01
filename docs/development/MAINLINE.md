# Clever JVM-first mainline: what to finish, what not to do

**This is a stable priority and delivery policy, not a CI status report.** Read the [live JVM GA ledger #72](https://github.com/funky-eyes/clever/issues/72), [current `main`](https://github.com/funky-eyes/clever/tree/main), [third-party redistribution #85](https://github.com/funky-eyes/clever/issues/85) and [load/HA acceptance #86](https://github.com/funky-eyes/clever/issues/86) for current evidence. The previously accepted, unpublished JVM RC at `4b2f378315c2cdaf16c37e31d39d4cb1a2e08b70` remains historical **exact-tree** evidence, not a substitute for validation of later commits.

## One deliverable

**A secure, documented, deployable Java 25 JVM MCP gateway with the supported core API flows and verified durability.** Native Image is a separate later release. ContextForge feature-by-feature parity and every management UI page are *not* automatic prerequisites; explicitly scope any exclusions in release documentation.

### Required to ship (P0)

1. **Close actual core correctness regressions**: authenticated MCP Tool list/call, JWT/Workload/RBAC reauthorization, current resource version fences, input-schema validation, bounded external dispatch, durable Tasks/outbox/MRTR within the explicitly enabled scope. Do not weaken fail-closed security on a test failure.
2. **Complete release-grade acceptance**: exact-SHA JVM and PostgreSQL/MySQL CI; representative multi-node authenticated MCP load, bounded failure injection, longer soak, latency/error/resource evidence, hardware/config details and reviewed release-owner SLOs. Bounded on-runner dual-JVM failover does not substitute for [#86](https://github.com/funky-eyes/clever/issues/86).
3. **Set realistic product scope**: confirm which ContextForge-related management, OAuth/SSO, mTLS, Plugin, Direct Proxy and Console functions are supported at initial JVM GA. For optional paths without security or conformance evidence, document and disable them rather than overbuilding. Snapshot comparison: [v1.0.11 audit](../CONTEXTFORGE_V1_0_11_PARITY.md).
4. **Close distribution/legal blockers**: authorized `LICENSE`/`NOTICE`, third-party attribution and actual packaged files [#85](https://github.com/funky-eyes/clever/issues/85); tested startup, backup/restore and supported upgrade/rollback statements; exact-sha release assets verified by the operator runbook.

### Useful after P0 (P1)

- Incremental console completeness for the **existing** supported management features; API-first gaps must be accurately documented, not hidden with new optional UI layers.
- Localized, small correctness refactors where repeated bugs or a change request demonstrate a narrow class seam. Keep existing stores, auth and wire contracts intact.
- Measured query/outbox/hot-path optimizations only when a bottleneck is reproduced.

### Deliberately defer (P2)

- Native Image compilation and Native-specific workarounds until JVM GA is stable.
- New persistence technologies, caches, service decomposition, plugin engines and orchestration modules.
- Blanket ContextForge parity, exhaustive platform packaging, additional unrequested flags and speculative performance architecture.
- Rewriting historical audit prose to claim newly tested code was already present at the time of an old snapshot.

## Working sequence and stop rules

1. Check [#72](https://github.com/funky-eyes/clever/issues/72), [#85](https://github.com/funky-eyes/clever/issues/85) and [#86](https://github.com/funky-eyes/clever/issues/86); choose a **real blocker with evidence**. Do not create another PR simply because a niche test could be written.
2. Develop a **small, independent PR** against current `main`. Document the user-visible failure or release claim it closes; include targeted tests and avoid unrelated redesign.
3. Require full **GraalVM 25 JVM / Native Static** and **real PostgreSQL/MySQL Storage Matrix** on the **exact PR HEAD**, and zero unresolved Review Threads. Resolve any failure at the cause, then rerun both on the new HEAD.
4. Merge one accepted PR into `main`, then check the new integrated SHA has both gates green. [PR #54](https://github.com/funky-eyes/clever/pull/54) is already merged; do not target its historical development branch. Mainline integration is not public GA promotion.
5. Once P0 code and scope are stable, make a fresh single-parent canonical commit with exactly the validated tree, rerun both CI gates, then launch an independent JVM RC and independently verify installable JVM artifacts/provenance, SQL/HTTP3/MCP recovery and legal documentation. Existing RC assets are immutable evidence, not reusable GA approvals for another tree.
6. Have authorized reviewers sign off Clever’s applicable [load and HA evidence](https://github.com/funky-eyes/clever/issues/86), security and compatibility scope, legal attributions, and release notes **before** public promotion.

### Red lines

- GA status is **NOT_READY** while P0 [#85](https://github.com/funky-eyes/clever/issues/85) or [#86](https://github.com/funky-eyes/clever/issues/86) remains open without accepted evidence.
- A routine `Native Static` check, candidate artifact, local `/health` latency probe, two-process same-runner smoke or binary-to-binary same-version MySQL upgrade must never be relabeled Native GA, production soak or cross-version rollback.
- Documentation-only commits **change Git tree identity**; if included in the public release they need fresh exact-candidate verification.
- Preserve the Maven/Netty/JDBC/security architecture unless a concrete, repeatable user-impacting failure justifies a change.

## Where to work

- Architecture map: [architecture overview](../architecture/OVERVIEW.md)
- Test policy and unbreakable contracts: [AGENTS.md](../../AGENTS.md)
- Current code branch: [`main`](https://github.com/funky-eyes/clever/tree/main); [PR #54](https://github.com/funky-eyes/clever/pull/54) records the completed historical integration
- Operations, binary verification, legal: [JVM runbook](../jvm-ga.md), [legal gate](../GA_RELEASE_LEGAL_GATE.md)
- Documentation landing page: [docs README](../README.md)

