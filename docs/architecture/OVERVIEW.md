# Architecture review (historical)

This is a **dated design review**, not current implementation status, a security audit or GA certification. Its baseline was `feat/dual-jvm-aot-distribution` at `acf55d10502ac7a8c0b8b026c2d8b414fce941e8` on 2026-11-14, with reference research on 2026-11-15. For the maintained component and protocol map use [ARCHITECTURE.md](../ARCHITECTURE.md); for delivery priorities and live evidence use [MAINLINE.md](../development/MAINLINE.md) and [GA ledger #72](https://github.com/funky-eyes/clever/issues/72).

## Decisions and boundaries

- Keep explicit `CleverApplication` assembly, a transport-neutral request model and the existing Java/Netty gateway and JDBC-backed durable state. HTTP/1.1, HTTP/2 and HTTP/3 must share authorization and routing policy; avoid blocking Netty event loops. Maintain cross-instance Session, Task, Outbox and MRTR guarantees. H2 is for development/testing; no Redis runtime is required.
- Local REST/OpenAPI, federated MCP, A2A, gRPC and Virtual Servers use shared catalog and authorization boundaries. Recheck caller, resource and Workload scope at execution; keep plugins and bounded input validation within that boundary. The conceptual flow and its limitations are in [ARCHITECTURE.md](../ARCHITECTURE.md), not a guarantee of feature parity for every optional path.
- Keep credential classes separate. An OIDC ID Token and an API Access Token have different audience and trust requirements; do not infer API authorization from a valid OIDC JWT or forward local Bearer tokens unchanged. The [external bearer profile proposal](external-bearer-auth-profiles.md) describes a separate possible integration.
- Keep Direct Proxy, Task/MRTR extensions and preview behind their documented opt-in boundaries. Introduce new adapters, hot reload or policy machinery only for a documented contract and tested need; do not infer multi-node atomicity from a reload API or copy performance numbers from a different gateway.
- Preserve the exact-SHA separation of routine JVM/Storage Matrix checks, JVM release-candidate evidence and Native runtime acceptance. Static Native checks do not constitute a Native Image build or GA proof. Historical release risk assessments are not approvals for a later tree.

## Review priorities and reference comparisons

The review identified legal attribution [#85](https://github.com/funky-eyes/clever/issues/85), real multi-host load/HA evidence [#86](https://github.com/funky-eyes/clever/issues/86), and a clearly defined supported security and compatibility scope as release priorities. Its bounded two-JVM/MySQL observations did not establish multi-host/soak acceptance. Verify current status on the exact candidate rather than carrying the original priority table forward as a live report.

Large classes alone are not a reason for a rewrite. Extract a cohesive seam when a real change or defect needs it and preserve behavior with targeted tests. [Outbox performance](../NOTIFICATION_OUTBOX_PERFORMANCE.md) documents the ordering contract and evidence needed before optimization. Do not add a new storage system, event bus, microservice split, plugin runtime or blanket cache without a measured need and explicit contract.

The review considered [ContextForge v1.1.1](https://github.com/IBM/mcp-context-forge/releases/tag/v1.1.1) as a source of federation, OAuth and governance ideas, and [AISIX](https://github.com/api7/aisix) as a reference for proxy boundaries, streaming, policy and observability. Neither comparison establishes parity or makes Rust, Redis, etcd, an LLM provider API, or all upstream UI features a Clever GA requirement. Future provider translation and streaming require an explicit client contract and dedicated tests. The [v1.0.11 audit](../CONTEXTFORGE_V1_0_11_PARITY.md) is another dated assessment.

The original review also recorded the then-proposed ordering for JWT/OIDC fallback [#99](https://github.com/funky-eyes/clever/pull/99), JWKS caching [#100](https://github.com/funky-eyes/clever/pull/100) and `azp` [#96](https://github.com/funky-eyes/clever/pull/96). Those labels and priorities are historical, not claims about their current PR state. Treat authentication/data leaks, broken documented contracts, durable-state risks and exact-candidate recovery failures as concrete grounds for priority; evaluate other proposals against evidence and compatibility.

## Full historical review

The complete pre-consolidation text, including its priority table, comparison matrix and original action order, is preserved in Git:

```sh
git show aa9865d776da24fc07ad0a773a978a11744b775c:docs/architecture/OVERVIEW.md
```

The Git record preserves that text; it does not independently establish the availability or present status of the external issues, binaries or test environments it cites.
