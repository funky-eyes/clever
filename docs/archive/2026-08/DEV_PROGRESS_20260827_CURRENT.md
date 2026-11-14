# Clever current development state - 2026-08-27

Checkpoint target: 0.3.9-dev

## Verification boundary

This document describes code physically present in this worktree.
A full Maven reactor build is still NOT verified because Maven is unavailable in the current runtime and prior external dependency downloads were blocked by DNS/network restrictions.
JDK 21 / javac 21 are available.

## Storage abstraction / MySQL

Implemented and materialized:

- `StorageBackend` + `StorageBackendProvider` SPI.
- `StorageBackendFactory` opens storage through providers; the application bootstrap no longer constructs Hikari or individual `Jdbc*Store` classes.
- `StoreRegistry` supplies business-facing store interfaces.
- JDBC-specific registration is modular through `JdbcStoreModule` and `JdbcMigrationModule` ServiceLoader extensions.
- Core JDBC stores, Local Catalog, and A2A are separate JDBC modules.
- Database dialect abstraction (`DatabaseDialect`, provider/resolver, standard dialects).
- MySQL connector runtime dependency is present.
- Default H2 development URL runs in `MODE=MySQL`.
- MySQL documentation and optional real-MySQL smoke-test entry point are present.
- Schema migration uses JDBC metadata rather than relying on unsupported/non-portable `IF NOT EXISTS` forms for ALTER/INDEX operations.
- Long logical keys use SHA-256 stable hashes for fixed-width unique indexes where needed, avoiding MySQL utf8mb4 index-length failures.
- Provider-neutral Server association table `clever_server_entity(server_id, entity_type, entity_id)` replaces the old hard-wired Tool/Resource/Prompt association shape for active code paths. Legacy associations are migrated idempotently.
- `entity_id` is not constrained to UUID length, so future providers/plugins are not forced to use one ID shape.

Release target for this development line: MySQL support is mandatory. PostgreSQL code may remain but is not a release gate.

## MCP 2026-07-28 / network data plane

Already materialized:

- Stateless MCP 2026-07-28 request model.
- No legacy `initialize` / `notifications/initialized` or `Mcp-Session-Id` session model.
- Protocol/method/name header validation and `resultType` handling.
- HTTP/1.1, HTTP/2/h2c and HTTP/3/QUIC code paths.
- Netty boss/worker + Java virtual-thread business execution architecture.
- io_uring -> epoll -> NIO transport preference.
- bounded upstream responses, no automatic redirects, upstream target/SSRF policy.
- Tasks get/update/cancel with opaque local task IDs, JDBC routing, TTL, authorization binding and polling lease.
- `subscriptions/listen` JDBC notification journal, SSE, heartbeat, reauthorization and sensitive-payload encryption.

## Gateway federation / Virtual Servers

Already materialized:

- Gateway CRUD and MCP discovery/refresh.
- capability-aware refresh.
- stable child IDs / stable upsert; unchanged children do not churn version/updated_at.
- disabled Gateway children are hidden from MCP lists.
- Virtual Server CRUD and `/servers/{id}/mcp`.
- Server + child authorization enforced together.
- provider-neutral Server associations now support federated entities, local catalog entities and A2A agents.

## Local Tool / Resource / Prompt

Materialized as first-class local configuration instead of abusing federated snapshot tables:

- independent `LocalCatalogStore` and JDBC module.
- management CRUD APIs.
- Search integration.
- MCP tools/list + tools/call, resources/list + resources/read and prompts/list + prompts/get integration.
- Virtual Server association support.
- configuration export/import including symbolic provider-aware Server associations.
- conflict `rename` tracks source identity -> actual imported entity ID so imported Servers bind the newly-created object rather than an existing name collision.
- local REST Tool execution supports persisted passthrough fields such as URL/path/query/header mapping, timeout and allowlist.
- unsupported plugin chains fail closed rather than pretending a security plugin executed.
- execution-level test source exists for local REST tools.

## Auth / RBAC / OIDC

Already materialized:

- local session JWT vs revocable JDBC API token split.
- USER / TEAM / ROLE / PERMISSION and visibility/owner/team authorization.
- API-token chaining protection.
- local login, OIDC RS256 identity verification and JDBC authorization.
- OIDC endpoint policy is physically present: discovered JWKS defaults to issuer-host trust; cross-host JWKS requires explicit allowlisting; explicit administrator-configured JWKS URI is treated as an explicit trust choice.

## Configuration migration

Already materialized:

- `/export` and `/import`.
- AES-256-GCM portable secret envelope.
- dry-run plus skip/update/rename/fail strategies.
- selected_entities.
- JDBC import status with owner isolation/cleanup.
- Gateway/Server/Root apply path.
- Local Tool/Resource/Prompt import/export round-trip.
- imported owner/team/visibility fields are not trusted as target authorization policy.

## A2A - current newest work

Physically materialized after 0.3.8:

- independent `A2AAgentStore` abstraction and `JdbcA2AAgentStore` adapter.
- separate `A2AJdbcModule` registered through the JDBC store/migration ServiceLoader SPI.
- MySQL-safe durable A2A schema with fixed-width `name_hash` unique key.
- AES-GCM encrypted A2A auth configuration at rest.
- A2A management routes:
  - `GET /a2a`
  - `POST /a2a`
  - `GET /a2a/{id}`
  - `PUT /a2a/{id}`
  - `DELETE /a2a/{id}`
  - `POST /a2a/{name}/invoke`
  - `POST /a2a/{name}/jsonrpc`
- existing ContextForge-compatible permissions are used: `a2a.read/create/update/delete/invoke`.
- JSON-RPC A2A outbound executor with:
  - SSRF/target validation
  - redirects disabled
  - response-size bound
  - request timeout
  - A2A version/method normalization
  - controlled passthrough-header allowlist
  - sensitive/hop-by-hop header blocking
  - configured bearer/basic/api-key credentials
- A2A agents are exposed as MCP tools with the `a2a_<name>` namespace.
- A2A tools participate in `tools/list` and `tools/call` authorization.
- Virtual Servers can associate A2A agent IDs through the provider-neutral association model.
- Search API returns authorized A2A agents.

## A2A still incomplete

- A2A configuration export/import is not yet connected.
- A2A-specific unit/integration tests are not yet written in the current tree.
- richer ContextForge A2A capabilities remain: metrics/task persistence, UAID federation, plugin bindings, streaming/subscription details and broader agent protocol compatibility.
- current Clever A2A release path intentionally supports real JSON-RPC/generic A2A behavior first; unsupported custom agent transports should remain fail-closed.

## Important remaining work toward replacing ContextForge v1.0.7

Highest-value next work:

1. Complete A2A export/import + tests + Server round-trip regression.
2. Run real MySQL migration/store/application smoke tests when a MySQL endpoint is available.
3. Run full Maven reactor build/test/package once Maven/dependency access is available; fix any Netty/Jackson/API compilation mismatches.
4. Expand local REST Tool compatibility (remaining auth/passthrough/rate-limit/direct passthrough differences as required by v1.0.7).
5. Complete OAuth backend/DCR/resource/origin compatibility.
6. OpenAPI/REST Tool import generation.
7. A2A metrics/UAID/plugin binding and remaining wire compatibility.
8. audit/metrics/telemetry/CPEX/plugin infrastructure.
9. management Console parity.
10. GraalVM native-image verification and HTTP/1.1/2/3 interoperability/performance testing.

## Known release blocker

The codebase still has no successful full Maven reactor build in the current environment. Do not claim release/compile cleanliness until that is executed successfully.
