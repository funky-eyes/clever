# Clever

**Languages:** [English](README.md) | [简体中文](README.zh-CN.md) | [한국어](README.ko-KR.md) | [日本語](README.ja-JP.md)

Clever is a Java 25 / Netty-based AI and MCP gateway, with a JDBC-backed control plane and an MCP `2026-07-28` data plane. It is designed for ContextForge-style gateway use cases without a Redis runtime dependency.

**Release status:** the `0.3.42` source tree is a development/release-candidate baseline, **not a declared GA release**. JVM JAR and Native Image have separate, exact-artifact acceptance gates; see [current state](docs/CURRENT_STATE.md) and [release runbooks](docs/README.md#release-and-validation).

## Quick start

Use **GraalVM JDK 25** (CI uses the GraalVM 25.4 release line) and Maven; the reactor compiles with `--release 25`.

To configure login without exporting variables on every start, copy `distribution/conf/clever.properties.example` to `clever.properties` in the working directory, then set `clever.jwt.secret`, `clever.bootstrap.admin.username`, and `clever.bootstrap.admin.password`. Environment variables override file values.

```bash
mvn clean test
mvn clean package
java -jar core/target/clever-core-0.3.42.jar
```

The zero-configuration H2 database is for development only. For a real deployment configure a database, encryption key, authentication credentials and TLS explicitly; start with [configuration](docs/CONFIGURATION.md) and [storage](docs/STORAGE.md). Do not expose a development instance as a production service.

## What is in this repository?

| Module | Responsibility |
| --- | --- |
| `dependencies/` | Pinned Maven dependency management |
| `core/` | Netty HTTP/1.1, HTTP/2, HTTP/3; MCP/REST/A2A/gRPC adapters; auth, JDBC persistence, plugins and observability |
| `console/` | React/TypeScript/Vite management console, packaged by Maven |
| [`examples/mcp-benchmark-server/`](examples/mcp-benchmark-server/README.md) | Spring AI MCP upstream and reproducible three-protocol diagnostic driver |

Core design: Netty I/O dispatches bounded immutable requests to Java virtual-thread business execution; HTTP/3 shares routing and policy with HTTP/1.1 and HTTP/2. The data plane uses stateless MCP requests, JDBC-backed Tasks and subscriptions, Virtual Servers and governed upstream access. The gRPC-to-MCP Tool projection is **unary-only** on this baseline.

## Documentation

**Start at [docs/README.md](docs/README.md)** for the canonical documentation map and maintenance rules.

- [Current implemented state and remaining GA gates](docs/CURRENT_STATE.md)
- [Architecture and protocol contracts](docs/ARCHITECTURE.md)
- [Runtime configuration](docs/CONFIGURATION.md), [OAuth/security](docs/OAUTH_SECURITY.md) and [storage](docs/STORAGE.md)
- [Operations and observability](docs/OPERATIONS.md), [Workload identity](docs/WORKLOAD_IDENTITY_PROPAGATION.md) and [outbox performance evidence](docs/NOTIFICATION_OUTBOX_PERFORMANCE.md)
- [Native Image engineering](docs/NATIVE_IMAGE.md), [JVM GA](docs/jvm-ga.md) and [Native GA](docs/release-candidate.md)
- [ContextForge compatibility scope](docs/COMPATIBILITY.md) and [historical development archive](docs/archive/development-history.md)

For contributor/agent constraints see [AGENTS.md](AGENTS.md). Release candidates must pass the checks on the **exact commit and exact packaged binary**; green unit tests alone are not a GA declaration.

## Distributions and license

The [distribution guide](distribution/README.md) describes the JVM and Native Image archive layouts and the checks applied to exact release candidates. The [operator guide](docs/guide/README.md) is available in five languages; the management console supports Chinese and English.

Clever-owned material is licensed under **both** [Apache License 2.0](LICENSES/Apache-2.0.txt) **AND** the [Anti-996 License 1.0 (Draft)](LICENSES/Anti-996-1.0.txt); compliance with both is required, not a license choice. See [LICENSE](LICENSE), [NOTICE](NOTICE), [licensing policy](docs/LICENSE_POLICY.md) and [third-party release integrity](docs/GA_RELEASE_LEGAL_GATE.md). Third-party dependencies retain their own terms.
