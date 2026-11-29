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

<a id="mcp-ha-soak-2026-11-29"></a>

## Clever MCP one-hour HTTP/2 soak (2026-11-29)

At a target of 2,000 requests/s per method, all 14,398,953 submitted requests returned valid responses. The load generator left 1,047 scheduled requests unsent. Both gateways were Ready in all 1,078 status samples, with zero restarts or OOM kills.

**Test path.** Java load generator → HTTP/2 h2c → Gateway ClusterIP on port 6011 → two Clever replicas on separate nodes. `tools/call` continued through the upstream ClusterIP on port 18081 to two Spring AI replicas. Both Gateways shared PostgreSQL 16.

**Test machines.** Three shared k3s nodes each reported 4 vCPUs and about 7.5 GiB RAM. The load-generator Pod ran on a Xeon Silver 4114 node with a 4 CPU / 1,536 MiB limit and shared the node with one upstream replica and PostgreSQL. Each Gateway and upstream Pod had a 2 CPU / 2 GiB limit and ran GraalVM JDK 25 with ZGC and a 1,300 MiB heap.

![One-minute HTTP/2 throughput, client latency, Gateway CPU, memory, CFS throttling, and readiness curves](docs/images/benchmarks/mcp-ha-soak-2026-11-29.png)

| Method | Valid / scheduled | QPS | Mean RT | P99 | P99.9 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `tools/list` | 7,199,479 / 7,200,000 | 1,999.855 | 1.428 ms | 8.703 ms | 25.899 ms |
| `tools/call` | 7,199,474 / 7,200,000 | 1,999.854 | 2.865 ms | 15.988 ms | 67.863 ms |

[Full soak report and measurement notes](docs/benchmarks/README.md#mcp-ha-soak-2026-11-29) · [Soak topology and resource settings](docs/benchmarks/README.md#mcp-ha-soak-topology)

<a id="java-comparison-500k"></a>

## MCP gateway comparison with the Java benchmark

The Reactor Netty 1.3.7 Java benchmark used HTTP/1.1 and four closed-loop workers. Clever and AISIX ran 500,000 requests per method. Each cell warmed up list and call with 15,000 requests each, then waited five seconds. All three exposed four corresponding tools from one Spring AI upstream.

Context Forge's throughput in this setup was too low for the 500,000-request windows. The shortened measurements used 50,000 list requests (43.49 QPS) and 10,000 call requests (33.72 QPS).

**Test path.** The Java load generator, Gateway under test, and Spring AI upstream occupied three separate nodes. The client used each product's HTTP/1.1 ClusterIP. For `tools/call`, Clever reached the upstream Pod directly. AISIX and Context Forge reached the same Spring AI service through its ClusterIP.

**Pod limits.** The load generator ran on a Xeon E5-2630 v4 node with a 4 CPU / 1 GiB limit. Each product ran with one Gateway Pod at 2 CPU / 4 GiB. The upstream had a 2 CPU / 2 GiB limit.

![MCP gateway comparison with the Java benchmark](docs/images/benchmarks/mcp-java-comparison-500k.png)

| Product / version | Method | Successful / error | QPS | Mean RT / P99 / P99.9 |
| --- | --- | ---: | ---: | ---: |
| Clever 87adbaeb | `tools/list` | 500,000 / 0 | 5,124.5 | 0.776 / 1.720 / 7.495 ms |
| Clever 87adbaeb | `tools/call` | 500,000 / 0 | 1,973.2 | 2.024 / 7.541 / 15.375 ms |
| AISIX 1.11.0 | `tools/list` | 500,000 / 0 | 1,337.2 | 2.990 / 9.290 / 18.309 ms |
| AISIX 1.11.0 | `tools/call` | 500,000 / 0 | 1,480.0 | 2.580 / 7.501 / 14.717 ms |
| IBM Context Forge v1.1.1 | `tools/list` | 49,998 / 2 | 43.5 | 91.947 / 421.880 / 542.067 ms |
| IBM Context Forge v1.1.1 | `tools/call` | 10,000 / 0 | 33.7 | 99.971 / 516.938 / 713.965 ms |

In this batch, Clever reached 3.83× AISIX list throughput and 1.33× AISIX call throughput. AISIX used less container memory and had slightly lower call P99 and P99.9. Compared with the previous Clever HTTP/1.1 Java run, list QPS was 3.3% higher and call QPS was 5.9% lower.

[Full comparison, previous Java runs, and measurement notes](docs/benchmarks/README.md#java-comparison-500k) · [Comparison topology and resource settings](docs/benchmarks/README.md#java-comparison-topology) · [November 25 comparison](docs/benchmarks/README.md#earlier-comparison)

### Clever ZGC retest with only an explicit maximum heap

This HTTP/1.1 retest varied only the Gateway's `-Xms` setting. Each configuration ran 500,000 measured requests per method with four concurrent workers. Each cell shows QPS / mean container memory in MiB. The AISIX column uses the earlier comparison results.

| Method | Clever · fixed heap | Clever · no explicit `-Xms` | AISIX 1.11.0 · earlier comparison |
| --- | ---: | ---: | ---: |
| `tools/list` | 4,919.4 / 1,622 | 4,674.9 / 1,543 | 1,337.2 / 52 |
| `tools/call` | 1,722.5 / 1,626 | 1,578.2 / 1,538 | 1,480.0 / 53 |

With no explicit `-Xms`, mean container memory fell by 4.9% for list and 5.4% for call relative to the fixed heap. Throughput was 5.0% lower for list and 8.4% lower for call in these windows. [Full ZGC retest with latency, CPU, and heap samples](docs/benchmarks/README.md#clever-zgc-xms-ab)

### Clever G1 and ZGC retest with only an explicit maximum heap

Both collectors used `-Xmx1300m` with `-Xms` omitted. In this same-session HTTP/1.1 retest, each collector completed 500,000 requests per method with four concurrent workers and zero errors. Values are QPS / mean container memory (MiB) / P99.9 (ms).

| Method | G1 | ZGC |
| --- | ---: | ---: |
| `tools/list` | 4,998.5 / 400 / 7.724 | 4,469.1 / 1,545 / 10.781 |
| `tools/call` | 2,177.9 / 415 / 22.825 | 2,141.8 / 1,543 / 24.802 |

Relative to ZGC, G1's mean container memory changed by -74.1% for list and -73.1% for call. Throughput changed by +11.8% and +1.7%, respectively. [Full G1 and ZGC retest](docs/benchmarks/README.md#clever-g1-zgc-xmx)

## Distributions and license

The [distribution guide](distribution/README.md) describes the JVM and Native Image archive layouts and the checks applied to exact release candidates. The [operator guide](docs/guide/README.md) is available in five languages; the management console supports Chinese and English.

Clever-owned material is licensed under **both** [Apache License 2.0](LICENSES/Apache-2.0.txt) **AND** the [Anti-996 License 1.0 (Draft)](LICENSES/Anti-996-1.0.txt); compliance with both is required, not a license choice. See [LICENSE](LICENSE), [NOTICE](NOTICE), [licensing policy](docs/LICENSE_POLICY.md) and [third-party release integrity](docs/GA_RELEASE_LEGAL_GATE.md). Third-party dependencies retain their own terms.
