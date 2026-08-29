# Clever 0.3.28-dev development checkpoint

## Scope

This checkpoint closes the release-verification gap left by `0.3.27-dev`: the complete Maven reactor now runs in GitHub CI on GraalVM 25, and Native Image is enforced through exact reachability metadata plus an executable startup smoke gate.

## Reactor and toolchain compatibility

The full reactor surfaced issues that direct source-level checks could not detect. `0.3.28-dev` resolves them without weakening runtime contracts:

- Vite/TypeScript side-effect CSS typing is explicit through Vite client types.
- Console asset unpacking runs at `prepare-package`, so `mvn test` no longer requires a not-yet-packaged reactor artifact.
- Current OpenAPI/JSON Schema, OAuth URL normalization, MCP protocol-header, configuration-import and Registry tests are aligned with the implemented fail-closed semantics and isolated database fixtures.
- Vite 8 configuration uses ESM-native path resolution rather than legacy `__dirname` compatibility behavior.

## Native Image contract

GraalVM 25 is now exercised against the produced executable instead of metadata-only checks.

- The stale `**/**.sql` resource glob was removed; Clever has no runtime `.sql` resources because schema DDL is embedded in Java.
- `io.netty` is initialized at runtime. This prevents Netty static `InternalLogger` fields from capturing runtime-initialized Logback objects in the image heap and keeps logger selection consistent with the JVM build.
- H2's `sun.security.provider.SecureRandom` constructor is registered conditionally when `org.h2.util.MathUtils` is reachable, allowing H2 identity/sequence initialization under exact reachability metadata without opening unrelated reflection.
- `--exact-reachability-metadata` remains enabled. No fallback or broad Logback build-time initialization was introduced.

## Verification boundary

The authoritative `0.3.28-dev` lineage passes:

- Native Image metadata guard;
- deterministic dynamic-feature inventory guard;
- the complete Maven/JUnit reactor on GraalVM 25;
- GraalVM 25 Native Image compilation;
- native executable generation;
- an 8-second native startup smoke window, where any early process exit is a release failure.

The normal `main` Native Image workflow repeats the same guards after the authoritative ref is moved.

## Next stage

`0.3.29-dev` adds audit retention as an explicit opt-in operational subsystem: default-off retention, bounded portable JDBC delete batches, a capped background cleanup loop, configuration validation, and shutdown-safe lifecycle wiring. Archival/export remains separate from destructive retention.

## Git identity

All authoritative commits use `funky-eyes <jianbin@apache.org>`.
