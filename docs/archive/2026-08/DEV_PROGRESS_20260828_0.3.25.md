# Clever 0.3.25-dev development checkpoint

## Scope

This checkpoint makes GraalVM Native Image compatibility an engineering invariant while preserving the OpenAPI-to-REST-Tool work developed after 0.3.24.

### Native Image baseline

- Oracle GraalVM guidance is treated as an implementation constraint rather than a release-time afterthought.
- Clever-owned reachability metadata is under `META-INF/native-image/icu.funkye/clever`.
- Fixed JDBC observability proxy interfaces are explicitly registered.
- Service descriptors, SQL resources, and Console static assets are explicitly reachable.
- HTTP/HTTPS URL protocols are enabled for outbound MCP/OAuth/A2A/OTLP traffic.
- `docs/NATIVE_IMAGE.md` defines the closed-world engineering contract.
- A deterministic dynamic-feature inventory guards proxy/reflection/class-loading/ServiceLoader changes.
- `core` has a GraalVM Native Build Tools `native` profile with the Reachability Metadata Repository enabled.
- `scripts/build-native.sh` is the single local/CI native build entry point.
- GitHub Actions has a GraalVM Native Image gate with JVM tests, native compilation, bounded startup smoke, and artifact upload.
- Exact reachability metadata checking is enabled when prescribed by the Oracle Graal skill/toolchain guidance.

### OpenAPI -> REST Tool work carried in this development line

- OpenAPI import/generation creates first-class Local REST Tools.
- operation-scoped `$defs` transitive closure avoids multiplying the whole schema catalog into every Tool.
- external `$ref`/`$dynamicRef` are not delegated to downstream MCP clients.
- OpenAPI parameter serialization metadata is retained for runtime execution.
- protected HTTP headers cannot be reintroduced by an OpenAPI parameter.
- server/base URL structure is fail-closed.
- security overrides cannot silently downgrade a secured operation to open access.
- nullable/exclusive-bound schema compatibility is normalized.
- multi-scheme Security Requirement objects use AND/composite authentication semantics.
- re-import preserves operational overrides and already-provisioned auth secrets where safe.
- optional `LocalCatalogBatchStore` enables atomic JDBC multi-Tool import; atomic import fails closed for providers without batch support.

## Git identity

All new local commits use:

- name: `funky-eyes`
- email: `jianbin@apache.org`

The GitHub connector currently writes the account's different default web/API commit email, so it is not used to create final history until that GitHub default is changed or a transport preserving the local commits is available.

## Verification

- Native metadata JSON check: executable locally.
- Dynamic-feature inventory check: executable locally.
- Maven and Oracle GraalVM JDK 21 / Native Image have been provisioned in the development environment and real reactor/native build attempts are now part of the workflow.
- Full release acceptance still requires repeatable clean CI results with real MySQL and protocol interoperability coverage.
