# Clever development checkpoint - 2026-08-30 / 0.3.34-dev

## Immutable baseline

- Candidate branch: `chatgpt-sync-candidate-0334`
- Product baseline before this checkpoint: `faa9f310d636811bf3711cf91cb949057daaeb16`
- Parent: `83ea3d03fc36e04ca25eadafdf64d51520e92bbe`
- Author/committer policy: `funky-eyes <jianbin@apache.org>`
- JVM gate on `faa9f310...`: **307 tests / 0 failures / 0 errors / 2 skipped**
- Native metadata check: pass
- Native dynamic-feature inventory: pass (7 entries)

## Closed historical boundaries

- Historical import SHA `6f13b8997abcc0c1acdf574a3c442dbb16f751f4` is intentionally immutable and records the pre-fix regression: **290 / 2 failures / 0 errors / 2 skipped**. The two failures were the A2A and gRPC configuration round-trip cases caused by empty association arrays requiring unavailable providers.
- The compatibility fix is the later `24ebacef...`: empty `a2a_agents: []` and `grpc_services: []` are no-ops while non-empty associations retain strict validation.
- Unified gRPC SHA `59a4a4c3716ba5e91e4fccfccaa99eb064e9b80a` passed exact Native: JVM **286 / 0 / 0 / 2**, Native Image exit 0, expected 8-second smoke timeout exit 124.
- Final `0.3.33-dev` main SHA `7366f5584f28e5eaa211bc54fb2576a641e1f996` already passed its exact Native promotion gate.

## 0.3.34-dev completed since the 0.3.33 promotion

- gRPC server-stream transport and MCP registry integration are implemented and JVM-gated.
- Context Forge baseline was advanced to v1.0.8 and the architecture constraints were made explicit:
  - MCP downstream protocol is **2026-07-28 only**.
  - Durable state is JDBC-first; MySQL is a first-class production target.
  - Redis is not a runtime dependency.
  - MCP, A2A, REST/OpenAPI and gRPC converge on shared authorization, catalog, routing, task, audit and observability primitives.
- Plugin discovery foundation is implemented: `/v1/plugins`, `plugins.read`, filtering, redacted configuration and a Java `ServiceLoader` SPI. Exact Native validation for the plugin milestone passed.
- MCP Apps security policy is implemented with `ui://` validation, CSP/sandbox/permission rules, audience separation and feature-disabled-by-default semantics.
- JDBC AppBridge session foundation is implemented with 256-bit opaque identifiers, bounded TTL and SQL-time binding checks for principal, host MCP session and expiry; no Redis/local ownership cache is used.
- Local Tool/Resource `extensionMetadata` is persisted through `local_catalog` migration 4 and JDBC round-trip tests.
- Upstream MCP Apps metadata normalization is implemented in `faa9f310...`: canonical `_meta.ui` wins, deprecated `_meta["ui/resourceUri"]` is fallback-only, other extension namespaces are preserved, and local `extensionMetadata` is emitted on MCP descriptors.

## Current MCP Apps boundary

The metadata/security/session foundations are present, but AppBridge is not yet an enabled end-to-end feature. The next slice must:

1. advertise MCP Apps capability only when the feature flag and current authorization allow it;
2. expose the AppBridge control/RPC surface using the JDBC session store;
3. enforce the explicit four-method bridge allowlist;
4. re-run current-principal RBAC on every bridge RPC rather than trusting authorization captured at session creation;
5. bind UI resource loading to validated `ui://` metadata and CSP/sandbox policy;
6. add end-to-end tests and run an exact Native promotion gate on the resulting reachability-sensitive SHA.

## Context Forge parity work still open

- Plugin execution hook pipeline with deterministic ordering, failure policy, audit and metrics.
- External/runtime MCP plugin adapter suitable for GraalVM native deployments.
- Complete MCP Apps/AppBridge host-to-iframe behavior.
- Non-admin catalog registration endpoint.
- Consolidated layer-1 visibility filtering across every entity surface.
- Sandboxed jq-style filter support, if retained after security/native review.
- Login CSRF cookie-binding parity review.
- Vault/external-secret plugin integration including A2A credentials.
- Authentication/encryption-secret migration tooling.
- Continuous review against newer Context Forge releases/main rather than freezing parity at v1.0.8.

## Resume point

Resume from the candidate branch after this checkpoint commit. Do not repeat the 0.3.33 historical investigation. The immediate production task is the feature-flagged AppBridge capability/RPC layer on top of the already-green metadata policy, JDBC session store and extension metadata normalizer.
