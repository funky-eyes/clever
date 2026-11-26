# ContextForge v1.0.8 replacement baseline

**Historical comparison, not current feature status or release certification.** This document retains the v1.0.8 engineering checkpoint used by the later [v1.0.11 audit](CONTEXTFORGE_V1_0_11_PARITY.md). Check the current implementation and `docs/COMPATIBILITY.md` for present behavior. Feature parity means externally observable behavior and security, not copying ContextForge's Python or Redis implementation.

## Architecture constraints

The checkpoint required downstream MCP `2026-07-28` only, durable JDBC state without a Redis runtime dependency, and shared catalog, authorization, routing, Task and observability primitives for MCP, A2A, gRPC and REST/OpenAPI. Dynamic Java features require reviewed Native Image metadata and exact binary validation. Task and AppBridge security state are distinct from legacy MCP transport sessions. REST/OpenAPI Tools, A2A, and gRPC unary/streaming were architectural directions, not a blanket claim that every streaming operation is exposed as an MCP Tool; see `docs/ARCHITECTURE.md`.

The previous v1.0.7 checkpoint listed registry/federation, Virtual Servers, import/export, API-token scope, OAuth and token exchange, team operations, outbound SSRF protections, A2A authorization, root policy, metrics, tracing, audit and the admin UI. These are historical coverage claims; verify the individual contract rather than assuming full parity.

## v1.0.8 delta at the checkpoint

| Capability | Recorded status | Scope and qualification at the checkpoint |
| --- | --- | --- |
| Plugin discovery | Implemented foundation | `/v1/plugins`, `plugins.read`, filters, priority, config redaction and Java `ServiceLoader`; Native inventory tracks service loading. |
| Plugin hooks and remote MCP plugins | Implemented | Bounded, ordered MCP, Tool, Prompt, Resource, Agent and HTTP hooks with enforce/permissive, deadlines and bindings; remote plugin calls use governed upstream transport and strip protected credentials/session headers. |
| MCP Apps / AppBridge | Implemented | JDBC short-lived sessions, `ui://` policy, audience/association reauthorization, RPC lifecycle validation and data-plane audit; historical E2E coverage is not current release evidence. |
| Catalog registration | Implemented | `POST /v1/catalog/{id}/register` requires `servers.create` and `gateways.create` and reuses visibility and discovery checks without admin bypass. |
| Centralized visibility | Partial | Team/token filtering existed, but consolidation across entity families was not established. |
| Sandboxed jq | Implemented | Bounded worker protocol, deadlines and input/output limits; Native uses its own internal worker mode. Exact runtime needs validation. |
| Login CSRF cookie binding | Not applicable to the recorded architecture | Interactive login returned a no-store JSON Bearer token; management session authentication required `Authorization`, not a session cookie. |
| Vault plugin / A2A credentials | Pending on plugin runtime | The checkpoint required JDBC/external-secret compatibility and no Redis dependency. |
| Secret re-encryption | Implemented | CAS-fenced batches, integrity and keyring/current-key fences, with RBAC-protected audited maintenance operations. |

## Observability, file types and promotion

The historical baseline described bounded-cardinality HTTP/MCP/upstream/A2A/Task/subscription, JDBC, executor, Netty and JVM metrics, JDBC audit, W3C trace context and bounded OTLP/HTTP export. Entity identifiers, credentials, SQL text and binds must not be metric labels. Consult `docs/OPERATIONS.md` and `docs/GATEWAY_METRICS.md` for the maintained contract.

`FileTypeAllowlistPlugin` defaults to optional evidence: reject explicitly disallowed extension/MIME values, while missing evidence is allowed; reject malformed or conflicting MIME aliases. `CLEVER_RESOURCE_FILETYPE_STRICT` defaults to `false`; setting it to `true` requires each configured extension and MIME dimension to be present and allowed on the final content; compound suffixes such as `.tar.gz` match whole suffixes. This does not bypass URI or outbound target checks. The maintained summary is in `docs/COMPATIBILITY.md`.

A JVM test alone does not establish Native parity. Release acceptance for affected dynamic behavior requires the applicable static metadata/inventory checks and exact-candidate Native runtime evidence; follow `docs/NATIVE_IMAGE.md` and the [JVM](jvm-ga.md) / [Native](release-candidate.md) release runbooks for the actual current gate.

## Full checkpoint

The complete original matrix and narrative remain in the repository history:

```sh
git show aa9865d776da24fc07ad0a773a978a11744b775c:docs/CONTEXTFORGE_V1_0_8_BASELINE.md
```

A distributed archive may not contain Git history; retrieve it from a full repository clone. Historical wording does not establish a current behavior or an accepted release.
