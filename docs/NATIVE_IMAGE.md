# Native Image engineering contract

Clever treats GraalVM Native Image compatibility as a design constraint, not as a release-time metadata patch.

## Rules for production code

1. Prefer direct calls, explicit registries, generated code, and `ServiceLoader` over runtime classpath scanning.
2. Do not add unconstrained `Class.forName`, reflection over arbitrary application classes, runtime bytecode generation, or dynamic class loading in core request paths.
3. If JDK dynamic proxies are unavoidable, keep the interface set closed and register it under `META-INF/native-image/icu.funkye/clever/proxy-config.json` in the same change.
4. Runtime resources required by the executable must be explicitly reachable. Service descriptors, SQL resources, and Console static assets are covered by the resource configuration.
5. Storage/provider SPI implementations must remain discoverable through normal service descriptors; do not replace the SPI with class-name strings in configuration.
6. New authentication, serialization, plugin, or transport code must be reviewed for reflection, proxy, resource, JNI, and class-initialization requirements.
7. Dependency-specific reachability metadata belongs to the dependency/tooling layer. Clever-owned metadata must stay limited to Clever-owned runtime behavior.
8. Native-only workarounds may not change protocol or security semantics relative to the JVM build.

## Current explicit metadata

The JDBC observability layer uses JDK proxies around the following fixed interfaces and therefore registers them explicitly:

- `java.sql.Connection`
- `java.sql.Statement`
- `java.sql.PreparedStatement`
- `java.sql.CallableStatement`

Runtime resources include service descriptors, SQL resources, and packaged Console static assets. HTTP and HTTPS URL protocols are enabled for outbound MCP/OAuth/A2A/OTLP traffic.

## Release gate

A release is not native-image ready until a clean environment runs the complete Maven/JUnit reactor and a GraalVM Native Image build, starts the produced executable, and exercises at least:

- storage provider discovery and real MySQL startup/migration;
- local/federated MCP list/call paths;
- OAuth discovery/token flows;
- REST Tool/OpenAPI-imported execution;
- HTTP/1.1 and the configured Netty native transports;
- TLS/SSL and OTLP HTTP export;
- Console static-resource serving.

The build must not rely on an unreviewed blanket reflection configuration generated from an unrelated workload. The tracing agent may be used to discover missing metadata, but generated metadata must be minimized and reviewed before commit.
