# Clever

**Languages:** [English](README.md) | [简体中文](README.zh-CN.md) | [한국어](README.ko-KR.md) | [日本語](README.ja-JP.md)

Clever is a Java 25 / Netty-based AI and MCP gateway, with a JDBC-backed control plane and an MCP `2026-07-28` data plane. It is designed for ContextForge-style gateway use cases without a Redis runtime dependency.

**Release status:** the development version is `0.3.42-SNAPSHOT`; this source tree is **not a declared GA release**. Release candidates use a frozen non-SNAPSHOT version and must pass separate, exact-artifact JVM and Native Image gates; see [current state](docs/CURRENT_STATE.md) and [release runbooks](docs/README.md#release-and-validation).

## Quick start

Use **GraalVM JDK 25** (CI uses the GraalVM 25.4 release line) and Maven; the reactor compiles with `--release 25`.

To configure login without exporting variables on every start, copy `distribution/conf/clever.properties.example` to `clever.properties` in the working directory, then set `clever.jwt.secret`, `clever.bootstrap.admin.username`, and `clever.bootstrap.admin.password`. Environment variables override file values.

```bash
mvn clean test
mvn clean package
java -jar core/target/clever-core-0.3.42-SNAPSHOT.jar
```

To run the backend from an IDE, start `icu.funkye.clever.CleverApplication` with the repository root as the working directory. The backend starts without a frontend build. If the console assets are missing, `/console/` returns HTTP 404. `mvn package` automatically runs npm and includes the built console in the JAR.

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

## MCP gateway benchmark: 2 CPU / 4 GiB (2026-11-25)

Diagnostic comparison against AISIX and IBM Context Forge, using the same Spring AI demo upstream and four HTTP/1.1 clients. Clever and AISIX completed 500,000 calls and lists each. Context Forge performance was too poor, so its `tools/call` run was stopped after about 39,500 successful upstream calls; a separate `tools/list` run completed 10,000 measured requests after 15,000 warmup requests and a 5-second wait. The interrupted call run has no final latency or error summary.

| Product / version | Method | Requests | QPS | Client mean / P99 | Avg CPU | Avg memory |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Clever `0.3.42` (`f2756fa`) | `tools/call` | 500,000 / 0 errors | 2,022.7 | 1.977 / 5.776 ms | 1.572 cores (78.6%) | 604 MiB |
| Clever `0.3.42` (`f2756fa`) | `tools/list` | 500,000 / 0 errors | 4,451.5 | 0.898 / 2.595 ms | 1.342 cores (67.1%) | 698 MiB |
| AISIX `1.11.0` | `tools/call` | 500,000 / 0 errors | 1,795.7 | 2.227 / 4.595 ms | 1.034 cores (51.7%) | 17.32 MiB |
| AISIX `1.11.0` | `tools/list` | 500,000 / 0 errors | 1,724.1 | 2.320 / 5.386 ms | 1.031 cores (51.6%) | 17.09 MiB |
| IBM Context Forge `v1.1.1` | `tools/call` (partial) | ~39,541 upstream successes / 500,000 target; errors unavailable | ~48.8 | unavailable | 1.820 cores (91.0%) | 817.7 MiB |
| IBM Context Forge `v1.1.1` | `tools/list` | 10,000 / 0 errors | 78.878 | 50.699 / 98.203 ms | 2.024 cores (101.2%*) | 781.5 MiB |

These are diagnostic, not equivalent-condition capacity results: visible Tool counts and authentication paths differ; Context Forge used two Gunicorn workers, SQLite, and a benchmark-only route-rate-limit override. Memory is `memory.current` for Clever and cAdvisor working set for AISIX/Context Forge, so the memory values are not directly comparable. *The interpolated CPU counter was 2.024 cores, effectively at the configured 2-core limit; see the report for sampling details. See the [full report, version digests, CFS throttling and measurement notes](docs/benchmarks/README.md#earlier-comparison).

## Distributions and license

The [distribution guide](distribution/README.md) describes the JVM and Native Image archive layouts and the checks applied to exact release candidates. The [operator guide](docs/guide/README.md) is available in five languages; the management console supports Chinese and English.

Clever-owned material is licensed under **both** [Apache License 2.0](LICENSES/Apache-2.0.txt) **AND** the [Anti-996 License 1.0 (Draft)](LICENSES/Anti-996-1.0.txt); compliance with both is required, not a license choice. See [LICENSE](LICENSE), [NOTICE](NOTICE), [licensing policy](docs/LICENSE_POLICY.md) and [third-party release integrity](docs/GA_RELEASE_LEGAL_GATE.md). Third-party dependencies retain their own terms.
