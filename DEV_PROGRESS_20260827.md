# Clever development progress - 2026-08-27

## Release gate for this development line

- MySQL is a required storage target.
- PostgreSQL support remains in the JDBC dialect layer but is not a release blocker for this line.
- Full Maven reactor and real MySQL execution are still blocked in the current container (no Maven/dependency cache/MySQL runtime).

## Storage abstraction

- Core application depends on `StorageBackend` / `StoreRegistry`, not Hikari or concrete JDBC stores.
- `StorageBackendProvider` plus `ServiceLoader` permits external storage implementations without changing MCP/auth/management services.
- JDBC has modular `JdbcStoreModule` / `JdbcMigrationModule` extensions.
- MySQL/H2-MySQL/PostgreSQL dialect detection is isolated below the service layer.
- Long unique keys use SHA-256 stable hashes to avoid MySQL utf8mb4/InnoDB index-width coupling.
- Virtual Server associations use provider-neutral `clever_server_entity(server_id, entity_type, entity_id)` rather than one FK table per catalog tree.

## First-class local catalog

- Independent Local Tool / Resource / Prompt persistence and management CRUD.
- Local entities participate in MCP lists/call/read/get, Search, Virtual Servers, subscriptions/list_changed, import/export.
- Federated Gateway snapshots remain separate from locally-authored configuration.
- Local Tool secrets are encrypted at rest.

## ContextForge-style REST Tool passthrough

Persisted and validated fields:
- `base_url`
- `path_template`
- `query_mapping`
- `header_mapping`
- `timeout_ms`
- `expose_passthrough`
- `allowlist`
- `plugin_chain_pre`
- `plugin_chain_post`

Runtime currently supports path/query/header mappings, bounded responses, SSRF target policy, per-tool allowlist, auth headers, timeout and body construction.
Non-empty plugin chains are fail-closed until CPEX execution exists; Clever does not silently claim security plugins were enforced.

## Portable Virtual Server associations

- Export descriptors now explicitly identify `provider: gateway|local`.
- Local Tool/Resource/Prompt associations are no longer silently dropped from Server exports.
- Unresolved or provider-ambiguous associations fail export.
- Import resolves local symbolic keys after local entity apply.
- `conflict_strategy=rename` records source key -> actual imported entity id, so Servers bind the renamed imported entity instead of an existing conflict.
- Selected dependencies that fail apply cannot silently fall back to stale target entities.

## Tests authored in this batch

- Local catalog migration expected at v2 and passthrough fields persisted round-trip.
- Provider-neutral Server association coverage in MySQL-mode migration tests.
- Configuration export local symbolic association coverage.
- Configuration import local rename -> Server binding coverage.
- Dry-run rejects unsupported Tool plugin chains before apply.
- Local Tool executor coverage for path/query/header/body mappings, allowlist rejection and CPEX fail-closed behavior.

## Validation limitation

A source-wide `javac` parse attempt found no new syntax diagnostics in this batch, but compilation cannot resolve third-party Jackson/Netty dependencies in the current runtime. This is not a substitute for `mvn test`.

## Next highest-value work

1. OIDC discovery/JWKS trust-boundary hardening.
2. Continue REST Tool parity (rate limiting semantics/direct passthrough where required by v1.0.7).
3. A2A Agent model and provider-neutral Server association.
4. OAuth backend/DCR and remaining ContextForge wire parity.
5. CPEX/plugin execution, telemetry/audit/metrics parity, Console.
6. Real MySQL integration test + full Maven reactor + HTTP/1.1/2/3 interoperability + native-image verification.
