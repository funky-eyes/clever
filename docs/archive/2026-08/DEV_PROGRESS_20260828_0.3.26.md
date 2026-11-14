# Clever 0.3.26-dev development checkpoint

## Scope

This checkpoint closes inconsistencies in the first Native Image baseline and turns the GraalVM path into an executable, reviewable release gate while preserving Java 21 source compatibility.

## Native Image changes

- Migrated Clever-owned proxy/resource registration from legacy split metadata to unified `reachability-metadata.json`.
- Kept JDBC metrics proxies explicit and closed over exactly `Connection`, `Statement`, `PreparedStatement`, and `CallableStatement`.
- Retains ServiceLoader descriptors, SQL resources, `logback.xml`, and Console static assets.
- Updated GraalVM Native Build Tools to `0.11.1`, as specified by the Oracle Graal skill used for this work, with the Reachability Metadata Repository enabled.
- The strict native profile uses `--exact-reachability-metadata`, disables fallback images, and configures missing-registration warning mode for native runs.
- Native CI uses GraalVM JDK 25; Maven source compilation still targets Java release 21.
- Added canonical `scripts/build-native.sh`; it refuses non-native toolchains and JDKs older than 23 for the strict gate.
- Added deterministic dynamic-feature inventory for proxy/reflection/ServiceLoader/dynamic-classloading/runtime-bytecode call sites.
- Native smoke requires the server to remain alive for the bounded startup window; any early exit fails CI.

## Verification boundary

This recovered runtime can run static checks but dependency-complete Maven/native execution remains a release verification step unless the current environment provides Maven, GraalVM and dependencies.

## Git identity

All commits use `funky-eyes <jianbin@apache.org>`.
