# Clever development checkpoint - 2026-08-26 current worktree

This file describes the materialized source tree, not conversational intent.

## Materialized MCP 2026-07-28 data-plane work

- Stateless request validation: no initialize handshake and no Mcp-Session-Id state.
- MCP-Protocol-Version / Mcp-Method / Mcp-Name and Mcp-Param header/body consistency checks.
- Required 2026 resultType handling; upstream results are no longer silently accepted without resultType.
- Per-request clientInfo/clientCapabilities forwarding preserves caller extension opt-ins.
- Conservative cache hints (`ttlMs=0`, `cacheScope=private`) on cacheable authenticated results.
- Streaming response abstraction wired into HTTP/1.1, HTTP/2 and HTTP/3 dispatch paths.
- Tasks extension implementation for tasks/get, tasks/update and tasks/cancel; removed tasks/list is not restored.
- Clever-owned opaque task IDs, JDBC routing state, original authorization boundary binding and Virtual Server binding.
- Task shape validation includes createdAt/lastUpdatedAt/ttlMs/status-specific payloads.
- Mutable task TTL/poll hints are refreshed from tasks/get while immutable task identity/createdAt are fail-closed.
- Missing-required-client-capability uses the standardized -32003 shape and is distinguished from RBAC -32003.
- Tasks capability is advertised only when encrypted task-handle persistence is actually available.
- subscriptions/listen uses JDBC journal fan-out, SSE ACK/heartbeat/max lifetime, per-poll reauthentication and task polling leases.
- Failed task polls release only the caller-owned lease and schedule a bounded retry.

## Registry and Virtual Server work

- JDBC Gateway/Tool/Resource/Prompt registry and ContextForge-style management surface.
- Gateway refresh uses deterministic child IDs and stable in-place upsert.
- Semantically unchanged refreshes preserve `version` and `updated_at`; changed rows update in place.
- Missing upstream children alone are deleted, preserving Virtual Server FK associations for unchanged entities.
- Virtual Server persistence, associations, CRUD management API and `/servers/{id}/mcp` scoped data plane.
- Server association validation prevents a Server from broadening child visibility.
- Server update authorizes against the persisted old scope before validating caller-supplied target scope.
- Server-bound tasks and subscriptions re-check current Server authorization/association state.
- Gateway scope changes propagate to imported children in the same transaction.

## ContextForge compatibility work

- `POST /gateways` returns 200; `POST /servers` returns 201.
- Main registry lists support include_inactive/team_id/visibility/limit/cursor/include_pagination; tools also gateway_id.
- Paginated object envelopes use entity field + `nextCursor`.
- Gateway/Tool/Resource/Prompt management JSON now exposes owner_email alongside Clever's internal owner_id.
- Gateway creation/update accepts owner_email and resolves it through the local identity authority.
- 2026 upstream transport is normalized to `STREAMABLEHTTP`.
- Refresh only calls tools/resources/prompts list methods declared by server/discover capabilities.

## Outbound security hardening

- Runtime upstream URL validation rejects user-info/fragments and resolves every target before each request.
- Private RFC1918/ULA networks are denied by default; they can be explicitly enabled globally or by private-host allowlist.
- Loopback/link-local/metadata-style targets require an explicit host allowlist even when broad private networks are enabled.
- Unroutable/multicast targets are always rejected.
- Current Java HttpClient transport still has a DNS validation-to-connect TOCTOU window; strict DNS pinning remains a Netty upstream-client follow-up.
- Upstream JSON/finite-SSE responses are read with `CLEVER_UPSTREAM_MAX_RESPONSE_BYTES` instead of unbounded `BodyHandlers.ofString()` buffering.
- Upstream Authorization is not inherited from the downstream Clever credential; locally configured encrypted gateway headers are used instead.

## Database work

- Task binding carries gateway/upstream task/creator/source authorization/server/polling lease state.
- Notification journal uses ordered DB identity sequence and encrypted sensitive payload/key fields.
- Added task polling and notification cleanup/filter indexes.
- New task rows have a cascading Virtual Server FK for server-bound tasks.
- Added idempotent nullable task-column ALTERs for intermediate development databases.

## Regression tests added

- MCP handler/header validation and header codec behavior.
- Gateway streaming response and virtual-thread executor behavior.
- Task capability, protocol shape, status fingerprint and JDBC lease ownership behavior.
- Stable JDBC refresh/version preservation and Virtual Server association preservation.
- Virtual Server old-scope update authorization.
- Upstream target/SSRF policy and bounded response-reader behavior.

## Verification status

- JDK 21 is available.
- `git diff --check` passes.
- `UpstreamTargetPolicy` and `CleverConfig` compile with the local JDK; a pure-JDK policy smoke test passes.
- Maven CLI is still unavailable in this container and external binary/package download attempts are blocked/timed out.
- No Maven dependency JAR cache is present, therefore the complete reactor and Netty/Jackson/JUnit dependent tests have NOT yet been executed.
- Do not treat this checkpoint as release-ready until a real `mvn test`/package run succeeds.

## Immediate next work

1. Continue ContextForge v1.0.7 control-plane compatibility (import status/audit, selective export/import, local entities, response shapes).
2. Implement true DNS pinning by moving the upstream HTTP transport to Netty while retaining SNI/Host for the validated hostname.
3. Add subscription authorization/event-filter integration tests.
4. Add automatic task/journal retention cleanup ownership appropriate for multi-replica deployment.
5. Run the full Maven reactor as soon as Maven/dependencies are available and fix every Netty 4.2 API mismatch.
6. Expand Console beyond Gateway CRUD to Servers, auth/tokens and registry browsing.

## Configuration migration work after 0.3.1

- Added ContextForge-shaped `GET /export` guarded by `admin.export` plus per-entity read/scope checks.
- Root-inclusive export additionally requires an unrestricted interactive platform administrator.
- Added portable AES-256-GCM export envelope compatible with ContextForge `services_auth` encoding (`SHA-256(passphrase)`, 12-byte nonce, URL-safe base64 without padding).
- `CLEVER_EXPORT_SECRET` is the preferred portable export passphrase; `CLEVER_ENCRYPTION_KEY` text is the fallback.
- Gateway `add_headers` and OAuth config never appear as plaintext in exported JSON. Secret-bearing exports fail closed when no export secret exists.
- Federated Tool/Resource/Prompt snapshots are intentionally excluded from configuration backup; they are re-discovered from exported Gateways.
- Virtual Servers carry normal association IDs plus `clever_associations` symbolic descriptors (`gateway_name` + entity key) to support cross-environment rebinding after Gateway refresh.
- Added ContextForge-shaped `POST /import` dry-run validation with `skip|update|rename|fail` conflict strategies.
- Import scope metadata is untrusted: imported `visibility`, `team_id`, and `owner_*` are not accepted as target authorization policy. Current safe apply design defaults imported managed entities to private ownership by the importer.
- `dry_run=false` now performs synchronous best-effort apply for Gateways, Virtual Servers and Roots with created/updated/skipped/failed accounting.
- Gateway apply runs before Server association rebinding; failed new-Gateway refresh removes the new row, while failed update refresh restores the previous Gateway configuration.
- Imported scope metadata remains untrusted; managed entities are currently imported as private resources owned by the importer (intentional safe divergence until Clever has ContextForge-style personal-team semantics).
- Gateway and Server import updates publish scoped `list_changed` invalidations; journal failure is surfaced as an import warning rather than misreporting committed configuration as rolled back.
- Dry-run and apply both reject plaintext OAuth configuration that lacks the encrypted Clever secret envelope.
- Added export/import crypto and planning regression tests. Full Maven execution remains blocked by the runtime's missing Maven/dependency cache.
