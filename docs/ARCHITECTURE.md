# Architecture and protocol contracts

## Execution and modules

```text
TCP (HTTP/1.1, HTTP/2) or UDP (QUIC / HTTP/3)
  -> Netty codec, route matching, request bounds
  -> immutable request envelope
  -> Java 25 virtual-thread business execution
  -> authentication + RBAC / Workload scope
  -> protocol adapter / catalog / execution
  -> audited, governed upstream or JDBC state
  -> response on owning event loop
```

- `dependencies/` pins the Maven BOM.
- `core/` owns Netty transport, auth, MCP, A2A, gRPC, REST/OpenAPI Tool execution, plugins, JDBC and telemetry.
- `console/` owns the React/Vite UI; Maven builds and packages the generated assets. Do not check build output into `core/src`.
- Transport preference on Linux is io_uring → epoll → NIO. Other platforms use NIO. Clever starts io_uring with one-shot `POLLIN` by default to avoid HTTP/1.1 keep-alive read stalls. An explicit Netty JVM setting overrides the default. The same authorization and routing policy applies across supported HTTP transports.

## MCP and the unified catalog

The downstream protocol version is fixed at **`2026-07-28`**: requests are stateless, without legacy `initialize` / `Mcp-Session-Id` semantics. The gateway validates protocol version, method/name/parameter consistency and result shapes. Tool, Resource and Prompt registries combine local catalog entries with discovered Gateway items, and Virtual Servers narrow the exposed scope.

Long-running MCP Tasks use opaque IDs and durable JDBC routing, owner/permission/scope checks, TTL and provider-version fences. `subscriptions/listen` reads a JDBC event journal and reauthorizes long-lived streams. Workload delegation must narrow, never amplify, the human identity scope.

OpenAPI imports create executable Local REST Tools with request/response limits, SSRF protection, bounded JSON Schema output validation and explicit upstream error semantics. gRPC reflection snapshots are persisted and version-fenced; the current MCP Tool catalog admits **unary** methods only. The presence of a server-streaming transport abstraction is not a blanket guarantee of streaming Tool projection.

## Trust and extension boundaries

- Authentication supports local credentials, JWT and configured OIDC. Gateway OAuth includes client credentials, per-user authorization code/PKCE, discovery and token exchange; see [OAuth/security](OAUTH_SECURITY.md).
- Authorization is rechecked at the actual execution boundary, including Virtual Server and Workload intersections. Remote headers, identities, target URLs and imported configuration are untrusted by default.
- Outbound HTTP/gRPC endpoints pass target-policy and response-size checks. Private/loopback destinations are denied unless explicitly allowed.
- Extensions run through a bounded Plugin pipeline; Java `ServiceLoader` and reviewed Native metadata are preferred over dynamic unbounded classpath loading.
- Workload identity assertions are derived from the authenticated principal, not caller-controlled identity headers; see [Workload policy](WORKLOAD_IDENTITY_PROPAGATION.md).

## Persistence, ordering and telemetry

Provider interfaces decouple the protocol core from JDBC stores. PostgreSQL is the primary JVM GA deployment target; MySQL remains an optional
externally provisioned JDBC backend with its driver loaded from operator-only
`libs/`, and H2 is a development convenience. No Redis runtime contract. Configuration import/export uses an encrypted portable secret envelope; imported owners and team scopes are *not* trusted as authority.

Outbox → journal publication preserves the existing database fence/lock order and durable cursor/Task version boundaries. See [storage ordering](STORAGE.md) and [outbox decision gate](NOTIFICATION_OUTBOX_PERFORMANCE.md).

Metrics avoid high-cardinality IDs and secrets. Audit is JDBC-durable; optional OTLP/HTTP JSON spans are bounded and best-effort. See [operations](OPERATIONS.md).

**Design constraint:** a new feature must preserve JVM/Native protocol and security behavior. Runtime evidence and promotion criteria live in the [separate release runbooks](README.md#release-and-validation), not in architectural aspirations.
