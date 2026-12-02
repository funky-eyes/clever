# Historical source baseline and release evidence

This assessment describes the cited prior `main` commit; it does not describe the later integration of PR #54. Consult [the GA ledger](https://github.com/funky-eyes/clever/issues/72) and the current source for current status.

**Reviewed 2026-11-15 against `main` commit `c0760b5c05993bbd44355d15ff6cfac60a746b94`.** The four Maven POMs use `0.3.41`. This document distinguishes source presence from runtime verification; it does **not** assert that the present or a future commit has passed release acceptance.

## Status

- **Source line:** `0.3.41`, release-candidate preparation; **JVM GA not claimed**, **Native GA not claimed**.
- **Java:** GraalVM JDK 25, Maven `--release 25`; normal PR CI performs JVM/static checks and real MySQL/PostgreSQL acceptance. Native compilation is reserved for manual diagnostics or exact Native RC.
- **Protocol:** downstream MCP version fixed at `2026-07-28` (no legacy initialize/session protocol fallback). Backend state is JDBC-based, no Redis required.
- **Console:** checked-in React 19 / Ant Design 6.6.5 console exists; API breadth must not be conflated with complete management UI coverage.
- **Unmerged work is excluded:** ongoing development PRs (including distribution/i18n PR #54 and OIDC-azp PR #96, whose base is another branch) are **not** part of the cited `main` snapshot. The draft JVM validation PR #83 is evidence work, **not a merge/promotion instruction**.

## Capabilities present in cited source

| Area | Scope and evidence (source, not GA certification) |
| --- | --- |
| Netty transport | Shared HTTP/1.1, HTTP/2, HTTP/3 dispatch: [server package](../core/src/main/java/icu/funkye/clever/server) |
| MCP | `server/discover`, Tools/Resources/Prompts, Task get/update/cancel and subscriptions: [McpGatewayHandler](../core/src/main/java/icu/funkye/clever/mcp/McpGatewayHandler.java), [tasks](../core/src/main/java/icu/funkye/clever/tasks), [subscriptions](../core/src/main/java/icu/funkye/clever/subscriptions) |
| Control plane | Gateway registry, Virtual Servers, Local Tools, OpenAPI import and management: [registry](../core/src/main/java/icu/funkye/clever/registry), [servers](../core/src/main/java/icu/funkye/clever/servers), [local catalog](../core/src/main/java/icu/funkye/clever/localcatalog) |
| Identity | Local/JWT/OIDC, RBAC, scoped Workloads, Gateway OAuth/DCR/token exchange: [auth](../core/src/main/java/icu/funkye/clever/auth), [upstream OAuth](../core/src/main/java/icu/funkye/clever/upstream) |
| Other protocols | A2A, gRPC registry/reflection; **only unary gRPC methods are projected as MCP Tools**: [A2A](../core/src/main/java/icu/funkye/clever/a2a), [gRPC Tool projection](../core/src/main/java/icu/funkye/clever/grpc/GrpcMcpToolProvider.java) |
| Extensions | Plugin pipeline, MCP Apps / AppBridge and bound resources: [plugins](../core/src/main/java/icu/funkye/clever/plugins), [AppBridge](../core/src/main/java/icu/funkye/clever/mcpapps) |
| Persistence and audit | JDBC providers/migrations, audit export/archive receipts and optional retention scheduler: [persistence](../core/src/main/java/icu/funkye/clever/persistence), [AuditRetentionService](../core/src/main/java/icu/funkye/clever/audit/AuditRetentionService.java) |
| Telemetry | Prometheus, low-cardinality runtime metrics and optional OTLP/HTTP JSON tracing: [observability](../core/src/main/java/icu/funkye/clever/observability) |

A class, code path or unit test is **not** proof of end-to-end interoperability or feature parity. Refer to the actual acceptance gate and runtime evidence for the candidate SHA.

## Verification standard and open gates

| Gate | Checked-in workflow | Meaning |
| --- | --- | --- |
| Source formatting | [spotless-check.yml](../.github/workflows/spotless-check.yml) | Must pass before JVM, Storage Matrix, release candidate or diagnostic jobs start |
| Routine JVM + Native static preflight | [graalvm-jvm.yml](../.github/workflows/graalvm-jvm.yml) | Compiles/tests JVM code and checks Native metadata; **no Native executable** |
| Cross-database + packaged JVM smoke | [storage-matrix.yml](../.github/workflows/storage-matrix.yml), called by routine CI | MySQL 8.4/PostgreSQL testing plus real JVM runtime smoke; does not imply every production DB configuration is certified |
| Exact JVM RC | [jvm-release-candidate.yml](../.github/workflows/jvm-release-candidate.yml) | Same SHA, real database, HTTP/3/session/restart, artifact checksums/provenance; see [JVM runbook](jvm-ga.md) |
| Exact Native RC | [release-candidate.yml](../.github/workflows/release-candidate.yml) | Strict Native Image binary + real PostgreSQL/TLS/QUIC/HTTP3 smoke; see [Native runbook](release-candidate.md) |

**Known evidence boundary:** previous Native smoke attempts encountered QUIC JNI / Logback reachability failures. Source/metadata fixes do not clear a GA blocker without a **new successful exact-candidate binary run**. The final JAR and Native binary must not be repackaged after acceptance.

## Corrections to old checkpoint claims

- `docs/STORAGE.md` now reflects actual PostgreSQL CI coverage; an old statement that PostgreSQL had no release acceptance gate described a **past checkpoint**.
- Optional audit retention **is implemented** in the cited source; its operation and archive-receipt fence are in [OPERATIONS.md](OPERATIONS.md).
- The old `0.3.2x` and `0.3.3x` “current development” notes are historical; see [archive](archive/development-history.md).
- ContextForge `v1.0.8` comparison is a scoped engineering baseline, **not** a claim of full certified version parity; see [COMPATIBILITY.md](COMPATIBILITY.md).

For any new release candidate, re-check `main` HEAD, the effective POM and frontend lockfile, the exact workflow run and the artifact SHA. Update this page on the same PR that changes those facts.
