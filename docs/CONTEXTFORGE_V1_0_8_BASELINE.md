# ContextForge v1.0.8 replacement baseline

Clever targets behavioral coverage of IBM MCP Context Forge `v1.0.8` while deliberately using a Java/GraalVM-native data plane and a JDBC-first persistence model. Feature parity is measured by externally observable gateway behavior and security invariants, not by copying ContextForge's Python/Redis implementation choices.

## Non-negotiable Clever architecture constraints

- **MCP protocol:** downstream MCP supports only `2026-07-28`. Legacy MCP protocol negotiation and compatibility paths are intentionally excluded.
- **Persistence:** durable gateway/control-plane and explicit long-running extension state use JDBC. MySQL is a first-class production target.
- **No Redis runtime dependency:** caches, leases, OAuth exchange coordination, tasks and future AppBridge state must not require Redis.
- **Protocol-neutral core:** MCP, A2A, gRPC and REST/OpenAPI adapters converge on shared catalog, authorization, routing, task and observability primitives instead of pairwise protocol-specific copies.
- **Native image:** every dynamic Java feature (reflection, service loading, resources, proxies or runtime discovery) is tracked by the native-image inventory and must pass exact Native validation before a milestone is promoted.

## Carried forward from ContextForge v1.0.7

Clever already carries the major v1.0.7 gateway baseline: root URI deny-by-default policy; API token scope enforcement; `/v1/search` and `/v1/catalog`; team membership operations; OAuth protected-resource behavior and RFC 8693 token exchange; gateway tool/prompt/resource counts; upstream header publication; A2A authorization; outbound REST SSRF controls; race-safe RBAC bootstrap; opaque data-plane subjects; configuration import/export; tool/resource/prompt/server/gateway registries; virtual servers and federation; OpenAPI-to-tool import; REST adapters; metrics, tracing, audit and the admin UI.

The JDBC layer includes MySQL-oriented dialect/migration behavior, refreshable registries, OAuth token-exchange coordination, audit persistence, task state and gRPC stream task state. Redis is not part of the Clever runtime contract.

## ContextForge v1.0.8 delta matrix

| Capability | Clever status | Notes |
| --- | --- | --- |
| Plugin discovery `/v1/plugins` | **Implemented foundation** | `plugins.read`, search/mode/hook/tag filters, priority ordering, config redaction and Java `ServiceLoader` SPI. Native dynamic-feature inventory explicitly tracks service loading. |
| Plugin execution hook pipeline | **Implemented** | `PluginPipeline` executes bounded deterministic MCP, Tool, Prompt, Resource, Agent and HTTP hooks with enforce/permissive behavior, deadlines, binding-aware configuration and low-cardinality failure handling. |
| Runtime/external MCP plugins | **Implemented** | `ExternalMcpPlugin` invokes configured remote MCP plugins through the governed upstream client, strips protected credentials/session headers and keeps dynamic JAR loading out of the Native Image contract. |
| MCP Apps / AppBridge | **Implemented** | JDBC-backed short-lived bridge sessions, strict `ui://` resource policy, audience/association reauthorization, explicit RPC lifecycle validation and data-plane audit are implemented and covered by E2E tests. |
| Non-admin catalog register endpoint | **Implemented** | `POST /v1/catalog/{id}/register` requires explicit `servers.create` + `gateways.create`, does not use admin bypass, and reuses existing Gateway visibility/team/owner and discovery paths. |
| Centralized layer-1 visibility filtering | **Partial** | Existing token/team filtering exists across catalog surfaces; v1.0.8 parity requires consolidating all entity visibility through one policy path. |
| Sandboxed jq filter execution | **Implemented** | `JqFilterSandbox` uses a bounded worker process protocol with startup/execution deadlines and input/output limits; Native mode launches the same executable in internal worker mode rather than shelling out to jq. |
| Login CSRF cookie binding | **Not applicable by architecture** | Clever interactive login returns a no-store JSON Bearer session token and does not authenticate management requests with cookies. Session APIs require `Authorization: Bearer`, so ContextForge's cookie-CSRF binding is not part of Clever's trust boundary. |
| Vault plugin including A2A credentials | **Pending on plugin runtime** | Credential storage must remain JDBC/external-secret compatible and must not introduce Redis. |
| Auth-encryption secret migration tooling | **Implemented** | `JdbcSecretReencryptionService` provides CAS-fenced batch re-encryption, integrity verification and keyring/current-key write fences; `SecretMaintenanceApi` exposes RBAC-protected, audited rotation operations. |

## MCP 2026-07-28 data plane

`McpGatewayHandler.PROTOCOL_VERSION` is fixed to `2026-07-28`; its request validator is constructed with that single value, and `server/discover` advertises only that version. The gateway does not preserve old-version fallback logic.

Long-running operations are represented by explicit durable task state rather than an implicit Redis-backed MCP session. This remains compatible with future extensions such as AppBridge: bridge sessions are an application security object with their own TTL and bindings, not a reintroduction of legacy MCP transport sessions.

## AI gateway protocol direction

Clever is not limited to MCP proxying. The target architecture is a protocol-neutral AI gateway in which:

1. REST/OpenAPI operations can be exposed as callable tools.
2. gRPC unary and streaming services can participate in the same catalog/task model.
3. A2A agents can be registered, authorized and invoked through shared policy.
4. MCP tools/resources/prompts/tasks remain the canonical MCP surface at protocol version `2026-07-28`.
5. Cross-protocol exposure is implemented through adapters over shared internal descriptors and execution contracts, so A2A↔MCP↔REST/gRPC conversion does not bypass authorization, SSRF controls, audit, tracing or task durability.

## Observability and audit baseline

Clever exposes low-cardinality Prometheus metrics for registered HTTP routes, logical MCP requests, actual upstream MCP attempts, A2A, tasks, subscriptions, the virtual-thread executor, audit persistence, JDBC latency/pools, Netty and JVM/process state. Runtime entity identifiers, SQL text/bind values and credentials are excluded from labels.

The JDBC audit trail supports RBAC-protected queries, bounded export, archive acknowledgement, recursive secret redaction and management-plane mutation coverage. W3C Trace Context and an asynchronous OTLP/HTTP JSON exporter provide request and outbound-attempt traces without embedding credentials, bodies or target URLs in default attributes.

## Resource file-type compatibility mode

`FileTypeAllowlistPlugin` keeps ContextForge's optional-evidence behavior by default: a configured extension or MIME allowlist rejects an explicitly present disallowed value, while a missing extension or MIME value is not rejected solely because the evidence is absent. Clever still rejects malformed or conflicting `mimeType` / `mime_type` aliases because accepting contradictory representations would make authorization parser-dependent.

Enterprise deployments that require positive evidence for every configured file-type dimension can opt into fail-closed enforcement:

```text
CLEVER_RESOURCE_FILETYPE_STRICT=true
```

The default is `false` for ContextForge compatibility. In strict mode, every configured extension and MIME dimension must be present and allowed on the final `ResourceContent` returned to the client. Compound extensions such as `.tar.gz` are matched as complete configured suffixes rather than being reduced to the final `.gz` component.

## Promotion rule

A parity item is not considered complete merely because its JVM tests pass. Changes that affect transport, serialization, service loading, reflection, resources or other reachability-sensitive behavior must pass the static native metadata checks, the dynamic-feature inventory, a full JVM suite, an exact GraalVM Native Image build and the startup smoke test on the exact product SHA.
