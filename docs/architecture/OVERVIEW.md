# Clever architecture overview and focused review

**Review baseline:** `feat/dual-jvm-aot-distribution` at `acf55d10502ac7a8c0b8b026c2d8b414fce941e8` (2026-11-14). The assessment is based on the source tree, existing runbooks and acceptance results; it is **not** a complete security audit or a GA certification. For changing acceptance results use [issue #72](https://github.com/funky-eyes/clever/issues/72).

## Main architectural decision

**Keep one Java 25 JVM gateway and one JDBC-backed source of truth; finish the existing product before adding another platform layer.**

- Maven reactor: `dependencies` (BOM), `console` (React/Vite/TypeScript, Ant Design 6.7.1), `core` (HTTP/MCP/routing/security and state), and `examples/mcp-benchmark-server` (Spring AI MCP upstream fixture and its benchmark driver). `distribution/` packages verified JVM/AOT binaries; `scripts/` holds focused checks and runbooks.
- The Netty ingress handles HTTP/1.1, HTTP/2 and HTTP/3/QUIC. Routes construct an immutable `GatewayRequest`, then dispatch business work on virtual threads, with replies written back through the transport.
- `McpGatewayHandler` validates MCP 2026-07-28 protocol framing and client capabilities; `RegistryMcpGatewayService` is the shared catalog Tool discovery/invocation path. Local REST/OpenAPI, federated MCP, A2A, gRPC and scoped Virtual Servers project onto this common data plane.
- Auth/RBAC and delegated Workload constraints apply to the authoritative current resource scope, not only cached login claims. Plugins and bounded input-schema checks belong inside the permitted dispatch boundary, not in a second independent gateway.
- Store interfaces and `StorageBackendFactory` select the JDBC backend; migration modules, optimistic version fences, encrypted Task/MRTR/credential state, notification journal and audit records share durable SQL. MySQL and PostgreSQL are release acceptance engines; H2 is a development/test backend. **No Redis requirement.**
- `CleverApplication` is the explicit composition root. Avoid introducing competing dependency-injection runtimes simply to conceal wiring.

### Request and state flow

```text
HTTP/1.1, HTTP/2, or HTTP/3 (Netty)
  -> immutable GatewayRequest / routing / authorization and Workload scope
  -> MCP protocol handler / management API
  -> current resource and schema checks / bounded plugin pipeline
  -> Local Tool | federated MCP | REST/OpenAPI | gRPC | A2A
  -> authenticated/limited outbound client or local executor
  -> canonical result, audit, metrics, optional Task/outbox state
                       |
                   Store interfaces
                       |
           JDBC PostgreSQL / MySQL (H2 development)
```

The diagram shows conceptual trust boundaries, **not** a guarantee that every optional execution path is feature-parity complete. Verify actual authorization behavior through contract tests.

## Strong existing choices worth preserving

1. **Common transport-neutral request model** instead of separate HTTP/3 business logic. Avoid duplicate protocol-specific auth paths.
2. **Durable JDBC state with current-identity checks**, including cross-instance Session and Task/Outbox/MRTR boundaries. Do not silently downgrade them to local memory on failover.
3. **Small opt-in boundaries** for Direct Proxy, its Task/MRTR extensions and preview. Keep them default-off where documented until explicitly accepted; do not add further flags absent a real user/security need.
4. **Exact-SHA CI and separate release tracks**. JVM full tests + Storage Matrix are ordinary gates; JVM RC also checks artifacts, startup, upgrade/restore and provenance. Native static verification is **not** a Native Image build.

## Focused risks and action, in priority order

| Priority | Concrete observation | Action / stop rule |
| --- | --- | --- |
| P0 | Public GA cannot proceed without authorized root `LICENSE`/`NOTICE` and third-party attributions | Human-reviewed legal gate [#85](https://github.com/funky-eyes/clever/issues/85). Never synthesize approval |
| P0 | Bounded two-JVM/MySQL crash and revocation passed, but real multi-host/soak/throughput/SQL fault budgets are not signed off | Work against [#86](https://github.com/funky-eyes/clever/issues/86); measure predefined error rate, p95/p99, resource and recovery targets |
| P0 | Partial ContextForge non-protocol compatibility and optional auth/SSO/OAuth surface | Define **explicit supported JVM GA scope**. Verify only security-critical promised paths; document or leave nonessential adapters disabled rather than implementing every competitor feature |
| P1 | Large individual core files increase review/testing surface: `ConfigurationImportService` (~150 KB), `RegistryMcpGatewayService` (~82 KB), `LocalCatalogManagementApi` (~81 KB) | **Do not rewrite by file size.** Extract a cohesive validator/assembler only when a real bug or a required feature touches the boundary, with tests and zero behavior drift |
| P1 | Old progress/checkpoints and parity audits can be confused with current product guarantees | Use the [documentation hub](../README.md) and [dated archive](../archive/README.md); prevent another accumulation of root-level status snapshots |
| P2 | Extra storage engines, new orchestration layer, alternate plugin runtime, blanket cache, speculative notification fence changes | **Defer** until the simple design shows a measured, user-impacting deficiency |

### Outbox optimization discipline

[Notification Outbox Performance Evidence](../NOTIFICATION_OUTBOX_PERFORMANCE.md) explicitly defers speculative validation pipelines, journal INSERT batching, fence redesign and single-active promoter leases until matching latency/lock-contention evidence exists. Preserve that decision. Do not turn design suggestions into mandatory GA work.

### What this review does **not** request

- No microservice split, Redis, new event bus, extra Maven modules, or replacement of the JDBC backend.
- No full rewrite of multi-thousand-line classes purely to satisfy a style metric.
- No premature Native Image compilation, broad compatibility matrix or complete competitor UI parity before the JVM product is ready.
- No attempt to make a docs-only commit pass as the frozen JVM RC without rebuilding exact-tree evidence.

## Reference-based gateway evolution (2026-11-15)

These are **engineering references, not parity claims or additional GA commitments**:

- [IBM ContextForge](https://github.com/IBM/mcp-context-forge/releases/tag/v1.1.1), latest reviewed public release **v1.1.1 (2026-11-10)**: MCP federation/virtual-server governance, OAuth token exchange, tool validation and explicit identity/security boundaries. The [dated v1.0.11 audit](../CONTEXTFORGE_V1_0_11_PARITY.md) remains a historical snapshot, not an assertion of current parity.
- [API7 AISIX OSS](https://github.com/api7/aisix), Rust AI gateway: a distinct proxy/data plane with a stable OpenAI-facing API, provider adapters, bounded streaming, rate limits, cache/guardrails/telemetry and declarative resources with atomic reload. AISIX's architecture is a useful comparison **without requiring Rust, etcd, Redis, or a second control plane in Clever**.

| Design area | Adopt in Clever's current modules | Explicitly do not assume |
| --- | --- | --- |
| Trust boundaries (ContextForge + AISIX) | Local session/API/workload tokens remain different credential classes. Approved OIDC ID Token profiles use client audience; independently opted-in external API Access Token profiles must use resource audience and explicit issuer/JWKS/type evidence. JDBC is sole authorization authority. | An OIDC-valid RS256 JWT is automatically fit for every API. Unverified token headers/claims establish trust. Local bearer tokens can be forwarded upstream unchanged. |
| Hot-path reliability (AISIX) | Keep Netty routing and immutable `GatewayRequest`. Avoid blocking operations on event loops; reuse validated immutable state and bounded clients. The scoped JWKS single-refresh regression belongs to [#100](https://github.com/funky-eyes/clever/pull/100). | Rewrite the JVM gateway in Rust, introduce Redis, replace JDBC, or promise AISIX latency figures without identical load/hardware. |
| MCP catalog and tools (ContextForge) | Preserve one `RegistryMcpGatewayService` path, Virtual Server visibility and caller-bound tool permissions. Contract-test list/call routing and connector failures, including independent JVM replicas. | Clone every UI/SSO/plugin option as initial-GA scope or negotiate unsupported MCP revisions. |
| LLM provider data plane (AISIX) | Keep any future provider translation, streaming, retry/circuit-breaking and cost metering behind existing outbound interfaces. Add adapters only against a documented external client contract and complete streaming tests. | Treat full OpenAI/Anthropic/Bedrock feature parity or semantic/ensemble routing as a mandatory JVM GA gate. |
| Configuration and observability (AISIX) | Validate configuration before exposure; preserve last-known-good state on a future reload path, bounded cardinality and p50/p95/p99 evidence from real authenticated flows. Avoid changing current configuration semantics without versioned tests. | Assume that merely adding a reload API provides atomic multi-node rollout or that a single-host benchmark proves HA. |

### Merge-first execution order

1. **P0, already evidenced:** Integrate the focused local JWT/OIDC fallback safety fix [#99](https://github.com/funky-eyes/clever/pull/99), while explicitly retaining the ID Token vs. Access Token gap documented in [external bearer profiles](external-bearer-auth-profiles.md).
2. **P0, in progress:** Review bounded, single-refresh JWKS caching [#100](https://github.com/funky-eyes/clever/pull/100) against its exact-head dual CI. Do not confuse a green Java static check with completed Native Image smoke.
3. **P0, requires a policy decision:** Keep strict OIDC `azp` [#96](https://github.com/funky-eyes/clever/pull/96) in Draft until real supported IdP token types, resource audiences and compatibility are approved. Implement external API Access Token opt-in *after* that decision; default off until approved.
4. **P0, release acceptance:** Clear authorized legal [#85](https://github.com/funky-eyes/clever/issues/85) and measured multi-host JVM HA/load/soak [#86](https://github.com/funky-eyes/clever/issues/86) on the exact candidate. They cannot be replaced by code review, a local probe, or competitor benchmarks.
5. **Post-GA or measured need:** Expand cross-provider LLM proxy APIs, declarative hot reload, distributed rate-limit backend and richer guardrails only when an accepted product contract justifies the complexity.

## Decision rules for future architecture changes

A change becomes architectural P0 only when it fixes a demonstrated authentication/data-leak risk, breaks a documented client contract, risks persistent state, or blocks exact candidate recovery. Otherwise prefer a targeted correction in the existing module, link the focused regression and baseline performance data, and keep compatibility. See [mainline plan](../development/MAINLINE.md).

## Related detailed specifications

- [Storage](../STORAGE.md)
- [Workload identity](../WORKLOAD_IDENTITY_PROPAGATION.md)
- [Notification outbox evidence](../NOTIFICATION_OUTBOX_PERFORMANCE.md)
- [ContextForge comparison (dated)](../CONTEXTFORGE_V1_0_11_PARITY.md)
- [JVM GA and legal runbooks](../jvm-ga.md)

