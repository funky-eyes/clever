# ContextForge v1.0.7 replacement baseline

The compatibility target is ContextForge `v1.0.7` (released 2026-08-04). The implementation strategy is behavioral compatibility at the control plane and a redesigned Java-native data plane.

## v1.0.7 deltas that Clever must carry forward

- Root URI deny-by-default policy and strict root payload validation.
- API token scope enforcement and management/data-plane separation.
- Unified `/v1/search` with token/team scope filtering.
- `/v1/catalog` support.
- bulk team-member creation semantics.
- OAuth authorization/resource handling improvements.
- RFC 8693 OAuth Token Exchange / On-Behalf-Of for caller-scoped downstream credentials, including JWT subject isolation, cache/single-flight behavior, and create/update SSRF validation.
- Gateway tool/prompt/resource counts.
- per-backend `add_headers` / `remove_headers` publication.
- A2A authorization hardening.
- outbound REST validation and SSRF protections.
- optimistic-lock/race-safe built-in RBAC seeding.
- opaque data-plane subject identifiers.
- configuration import/export visibility rules.
- tool/resource/prompt/server/gateway registry, virtual servers, federation, OpenAPI imports, REST adapters, observability, metrics and admin UI.

## Deliberate divergence

ContextForge v1.0.7 still contains session/cache infrastructure and Redis-dependent operational paths because it implements earlier MCP generations and additional chat/runtime features. Clever's MCP data plane is designed directly for `2026-07-28`, which is stateless at protocol level. Therefore Redis is not a mandatory Clever runtime dependency. Durable gateway/control-plane state will move to JDBC; explicit long-running MCP extension state can be persisted independently when the Tasks extension is implemented.

## Current Clever observability/audit delta

Clever now has a low-cardinality platform Prometheus layer covering registered HTTP route templates, logical MCP requests, actual upstream MCP attempts, A2A, tasks, subscriptions, the virtual-thread business executor, audit persistence, JDBC acquisition/query latency, Hikari pool gauges, Netty channel/event-loop gauges and JVM/process gauges. RFC 8693 cache/lease/exchange/401 counters remain part of the same `/metrics` scrape. Runtime entity identifiers, SQL text/bind values and credentials are deliberately excluded from labels.

The JDBC audit trail is queryable through RBAC-protected `/audit` APIs with bounded filters/pagination, recursive secret redaction and management-plane mutation coverage across Gateway/Server/local catalog/A2A/identity/team/token/root/OAuth/configuration surfaces. Request bodies are not copied into management audit context.

Clever now also has optional W3C Trace Context propagation plus a dependency-free OTLP/HTTP JSON trace exporter. Router spans use registered route templates; MCP/A2A CLIENT spans correspond to actual outbound HTTP attempts, so retry amplification remains visible. The exporter is bounded, asynchronous, supports collector headers/gzip, performs only bounded transient retries, and does not place runtime entity IDs, credentials, bodies or target URLs into default span attributes.

Audit retention/archival, richer storage/Netty saturation diagnostics, trace events/links, full OpenTelemetry SDK/exporter parity and exhaustive ContextForge field/dashboard parity remain incomplete.
