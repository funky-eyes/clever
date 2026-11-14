# Clever 0.3.33-dev development checkpoint

## Scope

`0.3.33-dev` adds first-class gRPC upstream support while keeping Clever's existing JDBC control plane and unified MCP data plane. The slice covers durable gRPC service registration, bounded server-reflection discovery, dynamic unary invocation, projection into `tools/list` / `tools/call`, Virtual Server scoping, and portable configuration export/import. Redis is not introduced.

## Durable gRPC registry and reflection

gRPC services are stored through `GrpcServiceStore` with target, TLS/reflection flags, encrypted-at-rest metadata, tags, timeout/max-message bounds, enablement and the standard Clever visibility/team/owner scope. Management targets are strict `host:port` values and pass `UpstreamTargetPolicy`, including import-time validation, so an offline migration cannot bypass outbound SSRF policy.

Server reflection produces a durable `GrpcDiscoverySnapshot` bound to the current service configuration version. A stale, unreachable or version-mismatched snapshot is not exposed to MCP. Reflection failure is recorded as unreachable rather than leaving stale method metadata authoritative.

## Unified MCP Tool projection

`GrpcMcpToolProvider` projects only unary reflected methods into the same Tool catalog used by the global `/mcp` endpoint. Streaming methods are deliberately excluded. The catalog is capped at 4096 exposed methods and each Tool name combines bounded service/method slugs with a SHA-256-derived suffix; a collision fails closed.

MCP authorization remains layered: the Tool surface still requires its normal `tools.read` / execution permission, while the provider also requires `grpc.read` for listing and `grpc.invoke` for invocation against the concrete service scope. Real invocation uses the dynamic protobuf descriptor path rather than generated stubs. Upstream gRPC failures become sanitized Tool errors; status descriptions, credentials, metadata values and arbitrary exception messages are not copied downstream.

## Virtual Server gRPC associations

Virtual Servers can carry `associated_grpc_services`. The association reuses the existing `clever_server_entity` storage model with entity type `grpc`, avoiding a provider-specific join-table hierarchy. `ServerRegistryService` validates existence, caller visibility and audience containment so a Server cannot widen access to a narrower gRPC service.

The Virtual Server MCP handler passes the associated gRPC service IDs into the same unified Tool dispatcher. Empty provider association arrays remain valid even when that optional provider store is absent; this preserves A2A-only and gRPC-only portable configurations without weakening validation for non-empty associations.

## Portable configuration round trip

Configuration export writes Clever-native gRPC services under `clever_extensions.grpc_services` and emits symbolic Server associations by service name. `grpc_metadata` is never serialized in plaintext; configured metadata is contained only in a `clever-grpc-service-v1` AES-256-GCM envelope and secret-bearing export fails closed when no portable export secret exists.

Import validates the complete extension before selection, supports the existing conflict strategies, applies imported gRPC scope as PRIVATE ownership of the authenticated importer, revalidates target policy, decrypts metadata only through the configured migration secret, and rebinds Server associations by service name rather than trusting source UUIDs. A successful create/update performs best-effort reflection refresh.

## Verification boundary

The authoritative `0.3.33-dev` product tip is `24ebacef7f8d33cfd37d6633c9b90929a1f8590b`. It passes:

- Native Image metadata guard;
- deterministic dynamic-feature inventory guard with 6 entries;
- the complete Maven/JUnit reactor on GraalVM 25: 290 tests, 0 failures, 0 errors, 2 skipped;
- JDBC gRPC service persistence and Virtual Server association coverage;
- reflection descriptor discovery and dynamic unary invocation coverage;
- unified MCP gRPC listing/invocation, permission and Virtual Server scoping coverage;
- portable gRPC export/import round-trip coverage, including encrypted metadata, SSRF target validation and symbolic association rebinding;
- compatibility coverage proving empty A2A/gRPC provider arrays do not require an absent provider store;
- exact GraalVM 25 Native Image compilation, native executable generation and the bounded 8-second startup smoke gate in workflow run `33262565693`.

## Next stage

The gRPC path is intentionally unary-first. A future streaming slice should map server/client/bidi streaming onto bounded asynchronous task/subscription semantics instead of holding the current unary Tool request open indefinitely. Additional work can also add low-cardinality gRPC runtime metrics and richer reflection/invocation diagnostics while preserving the current credential, payload and cardinality boundaries.

## Git identity

All authoritative commits use `funky-eyes <jianbin@apache.org>`.
