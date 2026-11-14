# Clever 0.3.10-dev progress - 2026-08-27

## Materialized in this checkpoint

- A2A first-class durable store remains storage-backend independent (`A2AAgentStore` + JDBC module).
- ContextForge v1.0.7 standard export/import entity set remains unchanged: tools, gateways, servers, prompts, resources, roots.
- Clever A2A portable round-trip is carried in top-level `clever_extensions.a2a_agents`, avoiding an incompatible unknown type inside standard `entities`.
- `clever_extensions.format_version=1`; unknown Clever extension fields fail closed to prevent silent partial restores.
- A2A auth configuration is encrypted in export using `clever-a2a-agent-v1`; plaintext auth_config import is rejected.
- Full document validation runs before selected_entities filtering, including A2A endpoint/type/timeout/auth/envelope validation.
- A2A import supports create/update/skip/fail/rename and defaults imported authorization scope to private ownership by the importer.
- A2A import is applied before Virtual Servers; symbolic Server associations rebind by A2A name and use the actual imported ID, including rename conflicts.
- Virtual Server export includes raw `associated_a2a_agents` plus portable `clever_associations.a2a_agents` descriptors.
- A2A create/update/import/delete and Server A2A association changes publish MCP tools/list_changed invalidations on a best-effort basis.
- Added deterministic `InMemoryA2AAgentStore` test support.
- Added configuration tests for A2A secret confidentiality, selective dependency export, import rebinding, rename conflicts, plaintext-secret rejection, selected_entities safety, and end-to-end export/import round-trip.
- Added A2AExecutor HTTP tests for v1 method normalization, A2A-Version, configured auth vs caller credential isolation, passthrough header filtering, and bounded-response fail-closed behavior.

## Verification performed

- POM files parse as XML.
- `javac` parse/type scan with project sourcepath found no syntax/constructor/method mismatch in newly changed files outside expected missing third-party dependency errors.
- Full Maven reactor is still NOT available in this runtime; no claim of release-ready compilation is made.

## Release gates still open

1. Full Maven clean test/package.
2. Real MySQL integration test against a running MySQL instance.
3. A2A task/event persistence and streaming/subscription parity.
4. Backend OAuth/DCR/resource/origin parity.
5. OpenAPI -> REST Tool import/generation parity.
6. Plugins/CPEX, metrics/telemetry/audit parity, console expansion, native-image and real HTTP1/2/3 interop/load testing.
7. Strict DNS pinning for outbound HTTP remains unresolved while Java HttpClient performs a second DNS lookup at connect time.
