# Clever vs. ContextForge v1.0.11 — non-MCP-protocol capability audit

> **Historical audit, not live GA scope (reviewed 2026-10-12).** All implemented/partial/CI-pending entries refer to the inspected source baseline below; later PRs, including Direct Proxy MRTR and newer cross-replica acceptance, may have changed behavior. Check [mainline scope](development/MAINLINE.md), [architecture](architecture/OVERVIEW.md) and [GA ledger #72](https://github.com/funky-eyes/clever/issues/72) before planning work. Do not automatically turn every parity gap into a release blocker.

**Audit date:** 2026-10-12. **Upstream released baseline:** [ContextForge v1.0.11](https://github.com/IBM/mcp-context-forge/releases/tag/v1.0.11), published 2026-09-28. **Clever inspected baseline:** PR #54, `61a1f3566ddd2b5e3e103f10132c7f6bb7079f1c` and its existing [v1.0.8 matrix](./CONTEXTFORGE_V1_0_8_BASELINE.md). This audit is not a promise of complete compatibility.

## Scope and rules

- Exclude only **legacy MCP protocol compatibility**. Clever intentionally supports downstream MCP **2026-07-28 only**. Protocol compatibility must never be used to mark an unrelated feature as implemented.
- Evaluate externally observable capabilities, authorization semantics and error handling—not Python/Java or Redis/JDBC implementation identity.
- **Implemented** requires a reachable code path and associated contract tests. **Partial** means a related endpoint exists but some v1.0.11 semantics differ. **Missing** means no corresponding documented/public route or integration was found in this source audit. **Unverified** requires targeted code or runtime evidence.
- Existing JVM gates cannot establish Native Image equivalence. Every Native-reachability-sensitive change requires exact-SHA compiled Native runtime evidence.

## v1.0.11 delta matrix

| Capability outside legacy MCP | Clever status | Source evidence and gap |
| --- | --- | --- |
| Gateway, virtual servers, tool/prompt/resource registry, RBAC, team-scoped visibility | **Implemented foundation** | `ManagementApi`, `GatewayRegistryService`, `RegistryMcpGatewayService`, `AuthService`, `IdentityAdminApi`; advanced edge cases still need conformance comparisons |
| Stateless 2026-07-28 MCP only | **Intentional difference — excluded** | `McpGatewayHandler`; never add a legacy-protocol fallback simply for parity |
| JDBC-backed configuration, Gateway OAuth, protected resource metadata | **Implemented foundation** | `GatewayOAuthApi` and `JdbcGatewayOAuthStore`; different credential-storage technology is acceptable |
| OAuth token status scoped to the caller (v1.0.11) | **Partial** | `GET /oauth/status/{id}` in `GatewayOAuthApi` is caller-authenticated and gateway-scoped; **not** the same unqualified `/oauth/status` contract |
| Remote upstream pagination with `nextCursor` | **Implemented foundation** | `GatewayRegistryService` iterates catalog pages with cursor and budget guards; maintain regression coverage for loops and mixed types |
| Tool preview / dry-run (v1.0.9–v1.0.11) | **Partial — local, federated, A2A and gRPC metadata; opt-in** | `LocalToolPreviewApi` uses dedicated `tools.preview` permission and a separately bounded `ToolPreviewSafePlugin` hook. Local/federated registration and projected A2A MCP schemas / version-fenced gRPC Reflection snapshots are read-only; A2A and gRPC also require resource-scoped `a2a.read` or `grpc.read`; gRPC preview narrows snapshot reads by Tool-name prefix and uses associated Service IDs for Server-scoped requests. Virtual Server preview requires `servers.use`, visibility, workload grants and exact `toolIds` / `a2aAgentIds` / `grpcServiceIds` association; disabled or stale registrations and ambiguities fail closed. No Tool invocation, Agent Card fetch, RPC or live reflection occurs. Active live pre-invoke Hooks are reported as skipped warnings without being executed, respecting current team/tool bindings; preview-safe plugins run only via the dedicated bounded Hook. A preview-only 8 MiB encoded output cap and 20,000-node/96-depth JSON guard fail closed before large preview transforms are validated or returned. Trusted Java plugins are not sandboxed. Full ContextForge API/UX conformance remains **unverified** |
| Live Tool input-schema validation before invocation | **Implemented for federated MCP/gRPC/A2A/local; exact-SHA CI pending for federation** | `RegistryMcpGatewayService.invokeToolAttempt` now validates the selected federated Tool's authoritative `inputSchema` against effective post-`TOOL_PRE_INVOKE` arguments **before** network dispatch and retry; it uses the bounded Native-safe validator already used for gRPC/A2A and local tools. Unsupported remote `$ref` and assertion keywords fail closed with MCP `-32602`. A loopback HTTP regression proves malformed input/plugin transforms cause **zero upstream calls**. At the shared Tool service entrypoint, an omitted `arguments` member retains the valid empty-object default, while an explicit `null`, scalar or array now returns MCP `-32602`, including AppBridge-originated invocations that bypass the standard MCP HTTP parser (new exact-SHA CI pending). This covers selected dispatch paths, not a general claim of full JSON Schema dialect or all ContextForge execution adapters |
| OIDC identity, RS256 JWT/JWKS verification | **Implemented foundation** | `OidcAuthenticator`; local JDBC authorization differs from ContextForge's multi-provider SSO UX |
| Live delegated API Token RBAC and no-cache sensitive admin responses | **Implemented — GraalVM 25 JVM + Storage Matrix SUCCESS on 50d8d44** | API Token JWT/catalog match is followed by live JDBC owner/team/permission reauthorization; bootstrap-subject tokens require the configured bootstrap trust anchor; Identity/Token API responses carry `no-store`, verified by H2 contract tests |
| Fail-closed cross-provider SSO linking, claims/role mapping and passwordless SSO-only users | **Missing / unverified** | No documented equivalent of `SSO_ALLOW_PROVIDER_LINKING` or multi-provider relinking rules; `OidcAuthenticator` alone is not feature parity |
| Inbound client certificate authentication (mTLS, v1.0.9) | **Unverified** | TLS and HTTP/3 exist, but client-certificate identity binding and mTLS auth mapping have no demonstrated acceptance evidence |
| Vault-backed OAuth credential store and A2A Vault injection | **Missing** | JDBC encrypted token storage and `A2AExecutor` exist; v1.0.8 baseline already marks Vault integration pending |
| Rich plugin ecosystem and plugin cross-hook context | **Partial** | `PluginPipeline`, Java ServiceLoader, external MCP plugins and built-ins exist; ContextForge's plugin breadth and cross-hook context propagation not demonstrated equivalent |
| Team search (`GET /v1/teams?search_query`) | **Partial — new scoped filtering in PR #54, CI pending** | `GET /teams?search_query` now searches case-insensitive team name and description **after** per-team RBAC checks; 500-character limit and invalid/duplicate query rejection tested. Clever has no team slug or ContextForge-compatible team-list pagination/cursor contract; this is not full v1.0.11 team-search parity |
| Recent activity feed and dashboard durable metrics | **Partial** | `AuditApi` and Prometheus/`MetricsApi` exist, but the unified recent activity and dashboard APIs/UX are not evidenced |
| API catalog registration and OAuth metadata | **Partial** | `CatalogApi` supports governed registration; catalog OAuth credential persistence and public URL construction behind ingress need explicit conformance tests |
| Cross-tenant lookup isolation, strict CORS origin allowlist, local-only schema refs | **Partial / security review required** | Scoped visibility and `CLEVER_ALLOWED_ORIGINS` exist; not sufficient to claim identical cache-key isolation, CORS and every schema validator's network behavior |
| Full administration UI: tools/resources/prompts/teams/users/tokens/catalog/plugins/audit | **Partial — not full UX parity** | The React/Ant Design 6.7.1 console covers login, Gateway CRUD, read-only audit browsing, **platform-admin-scoped user listing/creation**, and **team-scoped team listing/creation**. Team membership browse/add/remove, exact-team read authorization, and issuer-scoped OIDC pending-external-member browse/add/remove, and self-service Session list/revoke/logout-all are in PR #54 (new UI verification pending); atomic ordinary team role replacement (viewer/developer) with HTTP 409/403 recovery is in PR #54 (new CI pending); HTTP last-team-admin deletion protection and interactive atomic administrator handoff have passed the JVM/Storage Matrix gates on `448be3f1`; protecting the **last enabled** administrator when a disabled backup remains is the current unverified addition, with H2 and real PostgreSQL/MySQL regression coverage; legacy Java store deletion preserves old semantics; API-token management, tools, catalog, plugins and audit export remain incomplete UI areas |
| Managed deployment targets (OCP/Helm, FedRAMP/FIPS, TLS profiles) | **Unverified / partial** | JVM/AOT Linux amd64 archives exist as RC format; no evidence of ContextForge's full Helm/OCP PGO lifecycle equivalence |
| REST/OpenAPI, gRPC and A2A adapters | **Implemented foundation** | `OpenApiToolImportService`, `GrpcManagementApi`, `A2AManagementApi`; platform-specific behavior remains intentionally different |
| Internationalization | **This PR adds** | Five-language **usage guides** (`en-US`, `zh-CN`, `ja-JP`, `ko-KR`, `zh-TW`); Simplified Chinese/English UI with Ant Design locale + type-checked dictionaries |

## Explicit Gateway mode / Direct Proxy phase-one boundary

Gateway records now persist `gateway_mode=catalog|direct_proxy` with an
idempotent core migration 22. Existing code and records default to
`catalog`. Direct-proxy registrations never perform automatic discovery,
and manual refresh skips snapshots. Mode changes are rejected by both the
REST management API and the JDBC store to avoid orphaning previously
registered children and their Virtual Server associations.

The shared `GatewayDirectProxySelector` provides strict singleton header
parsing and a credential-free Gateway authorization preflight. It rejects
disabled, non-direct-proxy, private-nonowner, permissionless, Server-scoped
and workload-limited selectors. Preview still rejects selector-based dispatch, without upstream calls.
Live root-MCP `tools/list` and synchronous `tools/call` now support
explicit Gateway selection only with `CLEVER_DIRECT_PROXY_ENABLED=true`.
Unlike ContextForge's validation bypass, Clever performs bounded live Tool
discovery (8 MiB aggregate serialized JSON, 100,000 nodes, 96 levels,
2 KiB cursors), input-schema and header validation, and pre/post-dispatch
Gateway version/RBAC checks; invalid or inaccessible selectors never fall back
to the regular catalog. This is intentionally **partial parity**:
Gateway-scoped `tasks/get`, `tasks/update` and `tasks/cancel` plus
Task creation require a second explicit flag
`CLEVER_DIRECT_PROXY_TASKS_ENABLED=true` and an available encrypted TaskStore.
Task handles are opaque and permanently bound to the creator/workload,
Gateway selector and Gateway version; workload Server-scope narrowing also
revokes root-Gateway Task access. Independent JDBC service instances sharing
the same encrypted TaskStore can operate the same opaque handle, subject to
the same ownership and revocation checks. Revoked Task access is denied before
upstream retries and after results. Task subscriptions, interactive
`input_required` results, Virtual Server routes and AppBridge direct-proxy
execution remain disabled.
Catalog federated tools now revalidate their authoritative Tool, credential-free
Gateway metadata, and (when scoped) current Virtual Server before credential
hydration and immediately before each HTTP send, including OAuth 401
retry. Revocation during a plugin hook fails closed with no upstream calls.
This guard is reusable by eventual direct-proxy dispatch but does not enable it.

## Tool Preview HTTP contract verification against v1.0.11

The opt-in Preview endpoint is still **partial parity**, but its wire-level
response now uses ContextForge's Pydantic camelCase aliases
(`resolvedArguments`, `target.gatewayName`, `preHooksRun`) on both
`/tools/preview/{name}` and `/v1/tools/preview/{name}`. Empty bodies,
omitted `arguments` and explicit `arguments: null` all yield an empty
object. Route matching accepts slash-separated Tool names, ambiguous
registrations return HTTP 400 (not 409), and fixed preview errors use a
`detail` field. The preview-only byte/complexity guard continues to fail
closed before copying parsed argument trees or emitting partially serialized
responses. The HTTP loopback regression asserts wire-body, status, header
and alias equivalence, while a separate remote-upstream sentinel confirms
zero Tool dispatches.

**Known remaining differences:** Clever now offers an opt-in preview plugin
callback for a small, bounded allowlist of informational request headers
(`x-request-id`, `x-correlation-id`, `traceparent`, `x-custom-tenant`).
ContextForge forwards a broader header set after stripping sensitive fields,
so this is intentional **partial parity**, not identical hook semantics.
`x-custom-tenant` is caller-supplied and never an RBAC authority.
Clever rejects `X-Context-Forge-Gateway-Id` with HTTP 400 instead of
silently selecting another Tool; direct-proxy behavior, other plugin warnings
and administration UX remain missing or unverified. The handler-level loopback test is now supplemented by a true socket-backed
Netty HTTP/1 acceptance test using the production HTTP/1 codec, aggregator,
request adapter, security guard and dispatcher. Federated preview now resolves
candidate Tool names first and fetches only the non-secret metadata of their
corresponding Gateway IDs. JDBC previews never SELECT/decrypt OAuth config,
upstream URLs or static credential-bearing headers, and do not enumerate
unrelated tenants' Gateways. A corrupted-encrypted-columns regression proves
the metadata-only lookup survives unreadable secrets without touching them. The socket regression checks private/disabled/orphan/duplicate
Gateway candidates, unknown Tools and verifies no upstream calls.
It also checks both URL aliases,
slash-separated Tool names, 200/400/401/403/404/413/503 responses,
camelCase/no-store headers, current RBAC and Server association snapshots,
strict preview-header filtering, skipped live hooks and zero upstream calls.
This remains **partial parity**: the test does not cover TLS, HTTP/2, HTTP/3,
full deployment wiring, a running ContextForge instance or ContextForge
direct-proxy behavior. An exact-SHA CI PASS is required for the new test
before counting it as a verified gate.

## SEP-2243 x-mcp-header schema traversal budget

The MCP header codec scans registered (including federated/upstream) Tool input
schemas to locate `x-mcp-header` bindings. This traversal is untrusted
input, even when a Tool has no header annotations. The bounded parser now
rejects schemas deeper than 96 levels, requiring more than 20,000 visited nodes,
or declaring more than 128 mirrored header bindings. The same fail-closed
limits apply during Tool definition validation and before MCP/AppBridge Tool
invocation. Existing valid nested header annotations remain supported.
Regression tests cover deep and wide unannotated schemas and binding overflow;
the new exact-SHA JVM/Storage CI is required before claiming a production pass.

## PR #54 GA authorization fence — pending exact-SHA CI

Regular team member additions, initial team member lists and external pending OIDC enrollment now reject administrator role grants, including the legacy `owner` alias and batched mutations. Privileged user and role provisioning requires an interactive platform administrator; API Tokens remain usable for ordinary assignments. Existing OIDC `team_admin` pending records from previous versions are rejected during OIDC login **before** user creation or membership writes, and can be explicitly removed in the console by a team member manager. A new team's creator retains its initial administrator role through `teams.create`. This is a deliberate HTTP compatibility tightening, separate from the privileged interactive administrator transfer flow; verify the new exact HEAD before marking this as released. The Java store's trusted internal seed methods remain callable and are not a global database invariant. Full ContextForge administrative parity is still incomplete.

## Recommended priority (not automatically implemented)

1. **P0: Authorization/conformance.** Isolate per-caller OAuth status and tool lookup caches; validate remote schema refs and tool input schemas on every execution path; test TLS/mTLS claims and SSO account-link security boundaries. Fail-closed defaults are mandatory.
2. **P1: Tool preview.** Complete direct ContextForge API/UX compatibility and verify per-team `ToolPreviewSafePlugin` policies across A2A/gRPC projections; keep Tool execution and normal Tool hooks unreachable from preview.
3. **P1: SSO/Vault/Teams.** Add passwordless users and explicit SSO account-linking policy, Vault credential providers without introducing Redis, and team search with caller-scoped filtering.
4. **P1: Administration UI.** Expand beyond Gateway CRUD into managed Tools/Resources/Prompts, Catalog, Virtual Servers, API Tokens, Teams/RBAC, OAuth, A2A and observability. Each page must support English and Simplified Chinese; never expose credentials in UI logs/storage.
5. **P2: Operational parity.** Complete supported platform matrix, ingress public URL semantics, mTLS/TLS controls, activity views, autoscaling and real HA/upgrade/rollback scenarios.

## References

- [ContextForge v1.0.9 release](https://github.com/IBM/mcp-context-forge/releases/tag/v1.0.9)
- [ContextForge v1.0.10 release](https://github.com/IBM/mcp-context-forge/releases/tag/v1.0.10)
- [ContextForge v1.0.11 release](https://github.com/IBM/mcp-context-forge/releases/tag/v1.0.11)
- [Clever v1.0.8 coverage audit](./CONTEXTFORGE_V1_0_8_BASELINE.md)
- [Five-language user guides](./guide/README.md)
