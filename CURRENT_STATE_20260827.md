# Clever current state - 2026-08-27

This checkpoint preserves the latest recoverable materialized source. The code baseline is the complete `0.3.5-dev` source tree. No post-0.3.5 code edit is falsely claimed as materialized here.

## Materialized and present in source

### MCP 2026-07-28 data plane
- Stateless core: no initialize/initialized handshake and no Mcp-Session-Id.
- Protocol/method/name/parameter header-body consistency validation.
- Required `resultType` handling and conservative private/zero cache hints.
- HTTP/1.1, HTTP/2/h2c and HTTP/3 common immutable-request + virtual-thread business layer.
- Tasks: `tasks/get`, `tasks/update`, `tasks/cancel`; no removed `tasks/list`.
- Opaque Clever task IDs, JDBC task routing, authorization binding, mutable TTL/poll hints, task leases.
- `subscriptions/listen` backed by JDBC journal, encrypted sensitive event payloads, re-authentication and heartbeat/lifetime handling.

### Registry / federation / Virtual Servers
- JDBC Gateway/Tool/Resource/Prompt federated registry.
- Gateway `server/discover` + capability-aware refresh.
- Stable child IDs and in-place refresh; unchanged children preserve version/updated_at.
- Disabled Gateways do not expose child entities in MCP list results.
- Virtual Server CRUD and `/servers/{id}/mcp` scoped data plane.
- Server associations enforce information-flow constraints and old-scope authorization on updates.
- Server-bound tasks/subscriptions re-check current Server authorization.

### Identity / authorization
- Local interactive session JWT vs revocable JDBC API JWT split (`token_use=session|api`).
- Token chaining defense.
- JDBC users/teams/roles/permissions and ContextForge-style built-in role matrix.
- Team/private/public resource authorization.
- OIDC RS256 JWT verification exists; OIDC identifies the user while JDBC remains authorization authority.
- JIT provisioning support is present in the auth stack.

### ContextForge v1.0.7 control-plane compatibility
- Gateway CRUD/list shapes and pagination compatibility work.
- User/team/member administration and API token issue/revoke.
- `/v1/catalog` and `/v1/search`.
- Unified search includes Gateways, Tools, Resources, Prompts, Virtual Servers, Roots, Teams and Users according to local permissions; A2A Agents are still not materialized.
- Runtime Roots with default-deny policy.
- Configuration `GET /export` and `POST /import`.
- Portable AES-256-GCM export secret envelope.
- Import dry-run and synchronous apply for Gateways, Virtual Servers and Roots.
- Conflict strategies: `skip|update|rename|fail`.
- `selected_entities` is applied consistently to planning/apply/counts/dependency resolution.
- Imported team/owner/visibility metadata is never trusted as target authorization policy.
- JDBC import status persistence, owner-scoped status retrieval and retention cleanup.

### Outbound security
- Per-request upstream URL validation.
- Private network deny-by-default with explicit enterprise allowlist controls.
- Loopback/link-local/metadata targets require explicit host trust.
- Bounded upstream response body size.
- Downstream Clever Authorization is not blindly forwarded upstream.

## Verified locally
- JDK 21 is present.
- Pure-JDK security/config subsets and smoke tests previously passed.
- ZIP/source checkpoints have been integrity checked.
- `git diff --check` was clean on the materialized development worktree before the runtime mount was lost.

## Important verification gap
- Full Maven reactor compilation and JUnit execution are NOT verified because this runtime has no Maven executable/dependency cache and DNS/download attempts to Maven repositories have failed.
- Netty 4.2, Jackson, Hikari, JUnit and frontend build API mismatches therefore remain possible until a real `mvn clean test` / `mvn clean package` succeeds.
- Native-image build is not yet verified.

## Newly identified after 0.3.5 (analysis only; not claimed as code change)

### OIDC Discovery/JWKS trust boundary
`OidcAuthenticator` validates HTTPS, issuer equality, RS256 keys, response size, key strength and cache behavior. However a Discovery document may currently return a `jwks_uri` on a different host. That remote metadata could steer Clever to another HTTPS endpoint.

Planned fix:
- Discovery-derived `jwks_uri` should default to the same host as the configured issuer.
- Cross-host JWKS should require an exact `CLEVER_OIDC_ALLOWED_JWKS_HOSTS` allowlist.
- Explicit administrator-configured `CLEVER_OIDC_JWKS_URI` remains an explicit trust decision.
- Apply the same outbound target/DNS policy where appropriate and add regression tests.

## Major work still missing

1. Run and fix the full Maven reactor, including Netty 4.2.17 API compatibility, frontend build and native-image metadata.
2. Implement strict DNS pinning for upstream HTTP instead of Java HttpClient validation-to-connect TOCTOU; likely move upstream transport to Netty while preserving SNI/Host.
3. Complete OIDC Discovery/JWKS SSRF/trust-boundary hardening described above.
4. Add true local Tool/Resource/Prompt first-class configuration models. Current Tool/Resource/Prompt tables primarily represent federated Gateway snapshots, so full ContextForge local-entity CRUD/import/export parity is not yet complete.
5. Implement A2A Agents and Server-to-A2A associations/data-plane compatibility.
6. Complete backend OAuth flows/DCR/popup/resource/origin semantics; encrypted OAuth config storage exists but full flow parity is incomplete.
7. Complete selective export, richer import preview/status/audit parity, and exact error/status response compatibility across all control-plane endpoints.
8. Add OpenAPI/REST import/generation and ensure imports cannot broaden authorization or overwrite unauthorized resources.
9. Add plugin/CPEX hook compatibility, telemetry, metrics and full audit-trail parity.
10. Expand Console beyond the current basic management UI to Servers, users/teams, tokens, registry browsing, export/import and auth configuration.
11. Add full protocol/conformance and load testing: HTTP/1.1, HTTP/2, HTTP/3, SSE streaming, multi-replica subscriptions/tasks, revocation during long-lived streams.
12. Review automatic task/journal retention ownership for multi-replica deployments.

## Source integrity note
The live unpacked worktree disappeared from the runtime mount on 2026-08-27, but `clever-checkpoint-20260826-0.3.5-dev.zip` remained intact. This checkpoint is rebuilt from that complete archive and therefore preserves the latest materialized source without inventing later edits.
