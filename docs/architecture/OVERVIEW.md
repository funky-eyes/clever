# Clever architecture overview and focused review

**Review baseline:** `feat/dual-jvm-aot-distribution` at `acf55d10502ac7a8c0b8b026c2d8b414fce941e8` (2026-11-14). The assessment is based on the source tree, existing runbooks and acceptance results; it is **not** a complete security audit or a GA certification. For changing acceptance results use [issue #72](https://github.com/funky-eyes/clever/issues/72).

## Main architectural decision

**Keep one Java 25 JVM gateway and one JDBC-backed source of truth; finish the existing product before adding another platform layer.**

- Maven reactor: `dependencies` (BOM), `console` (React/Vite/TypeScript, Ant Design 6.6.5), `core` (HTTP/MCP/routing/security and state). `distribution/` packages verified JVM/AOT binaries; `scripts/` holds focused checks and runbooks.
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

## Decision rules for future architecture changes

A change becomes architectural P0 only when it fixes a demonstrated authentication/data-leak risk, breaks a documented client contract, risks persistent state, or blocks exact candidate recovery. Otherwise prefer a targeted correction in the existing module, link the focused regression and baseline performance data, and keep compatibility. See [mainline plan](../development/MAINLINE.md).

## Related detailed specifications

- [Storage](../STORAGE.md)
- [Workload identity](../WORKLOAD_IDENTITY_PROPAGATION.md)
- [Notification outbox evidence](../NOTIFICATION_OUTBOX_PERFORMANCE.md)
- [ContextForge comparison (dated)](../CONTEXTFORGE_V1_0_11_PARITY.md)
- [JVM GA and legal runbooks](../jvm-ga.md)

