<div align="center">

# Clever

### Unified AI Gateway for LLMs, MCP & Agents

Route, secure and observe your AI infrastructure from one place.

<a href="https://github.com/funky-eyes/clever/actions/workflows/graalvm-jvm.yml"><img alt="JVM build" src="https://github.com/funky-eyes/clever/actions/workflows/graalvm-jvm.yml/badge.svg?branch=main"></a> <a href="LICENSE"><img alt="Apache-2.0 AND Anti-996 1.0 Draft" src="https://img.shields.io/badge/license-Apache--2.0%20AND%20Anti--996%201.0%20%28Draft%29-blue"></a> <img alt="Java 25" src="https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&amp;logoColor=white"> <img alt="Netty" src="https://img.shields.io/badge/Netty-gateway-087f8c"> <img alt="MCP" src="https://img.shields.io/badge/MCP-tools-6750A4"> <img alt="A2A" src="https://img.shields.io/badge/A2A-agents-0066cc"> <img alt="Self-hosted" src="https://img.shields.io/badge/self--hosted-JDBC-2e7d32">

**[Quick Start](#quick-start)** &nbsp; · &nbsp; **[Documentation](docs/guide/en-US/README.md)** &nbsp; · &nbsp; **[Benchmarks](docs/benchmarks/README.md)** &nbsp; · &nbsp; **[Contribute](CONTRIBUTING.md)**

[English](README.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja-JP.md) · [한국어](README.ko-KR.md)

<img src="docs/images/clever-console-preview.png" alt="Clever console preview" width="920">

<sub>Console preview · fictional data, not a backend verification</sub>

</div>

**Release:** [0.3.42 JVM](https://github.com/funky-eyes/clever/releases/tag/0.3.42) · Java 25 · Native Image is not included. `main` is 0.4.0-SNAPSHOT; its documentation may describe newer capabilities. [Release notes](https://github.com/funky-eyes/clever/blob/0.3.42/docs/releases/0.3.42.md).

## What can you build?

| 🔌 One entrance for MCP servers | 🤖 One API for model providers | 🛠️ Turn REST APIs into agent tools |
| --- | --- | --- |
| Discover tools from multiple MCP endpoints and govern access through one gateway. | Route OpenAI-compatible requests across providers, with fallback and quotas. | Import OpenAPI operations and call eligible endpoints as MCP tools. |
| [Run the example →](examples/mcp-first-request/README.md) | [Run the example →](examples/llm-routing/README.md) | [Run the example →](examples/openapi-to-mcp/README.md) |

<details>
<summary>Capabilities</summary>

<a id="capabilities"></a>

## Capabilities

The following describes the development branch, not a guarantee that every feature is in 0.3.42.

| Area | What Clever supports |
| --- | --- |
| **MCP gateway** | Federate MCP servers and expose tools, resources and prompts through Virtual Servers. The downstream MCP protocol is `2026-07-28`, with discovery, Tasks and subscriptions. [MCP architecture](docs/ARCHITECTURE.md#mcp-and-the-unified-catalog) |
| **Agent and API integration** | Invoke A2A agents, register local HTTP tools and import OpenAPI operations. Project eligible A2A agents and unary gRPC methods as MCP tools. [Operator guide](docs/guide/en-US/README.md) |
| **LLM gateway** | OpenAI-compatible model discovery, chat in JSON or SSE, function tools, image input, embeddings and stateless Responses. Chat aliases can use the upstream Anthropic Messages adapter. [LLM guide](docs/llm-registry.md) |
| **Management and governance** | Configure gateways, Virtual Servers, provider credentials, model aliases and caller tokens in the React console. Team permissions, ordered LLM failover, usage accounting and shared quotas control access to models. Local login, JWT, OIDC and role-based access cover gateway identity. [Operator guide](docs/guide/en-US/README.md) · [OAuth and security](docs/OAUTH_SECURITY.md) |
| **Transport and observability** | Inbound HTTP/1.1, HTTP/2 and HTTP/3 over QUIC share routing and policy. Outbound HTTP uses Apache HttpClient Async. Prometheus metrics, logs, audit and optional OTLP tracing support operations. [Architecture](docs/ARCHITECTURE.md) · [Operations](docs/OPERATIONS.md) |

</details>

## Quick start

> **Let an agent check stock without reserving it** · [Run the Docker demo](examples/docker-quickstart/README.md)
>
> Imports a sample OpenAPI document and checks the read-only result with the JVM release. The first run builds a local image.

Use a compatible POSIX host and a Java 25 runtime. The 0.3.42 JVM release was built and tested on the GraalVM JDK 25.4 release line. The local example below uses OpenSSL to create private bootstrap credentials.

### 1. Download, verify, and extract the JVM installer

Download `clever-0.3.42-jvm.tar.gz`, `jvm-checksums.sha256` and `jvm-build-provenance.json` together from the [0.3.42 Release](https://github.com/funky-eyes/clever/releases/tag/0.3.42). The installer includes `lib/clever-core.jar`. The [distribution guide](distribution/README.md#build-an-installation-archive-with-maven) covers development builds from source.

```bash
sha256sum -c jvm-checksums.sha256
```

On macOS, use `shasum -a 256 -c jvm-checksums.sha256`. After both digests verify, unpack the installer.

```sh
tar -xzf clever-0.3.42-jvm.tar.gz
cd clever-0.3.42-jvm
```

<a id="configure-and-run-locally"></a>

### 2. Create the local configuration

Create a private `conf/clever.properties` for a fresh installation. This example binds to loopback, uses an H2 file under `data/` and generates credentials with OpenSSL.

```sh
(
  set -euC
  umask 077
  jwt_secret=$(openssl rand -hex 32)
  encryption_key=$(openssl rand -base64 32)
  admin_password=$(openssl rand -hex 16)
  cat > conf/clever.properties <<EOF
clever.auth.required=true
clever.jwt.secret=$jwt_secret
clever.bootstrap.admin.username=admin
clever.bootstrap.admin.password=$admin_password
clever.encryption.key=$encryption_key
clever.host=127.0.0.1
clever.port=6011
clever.tcp.tls.enabled=false
clever.http3.enabled=false
clever.db.dialect=h2
clever.db.url=jdbc:h2:file:./data/clever;MODE=MySQL;DATABASE_TO_LOWER=TRUE
clever.db.user=sa
clever.db.password=
EOF
)
```

### 3. Start Clever and check health

After saving `conf/clever.properties`, run this command from the extracted installer directory (`clever-0.3.42-jvm/`).

```sh
./bin/clever run
```

Clever runs in the foreground. Leave this terminal open and check health from a second terminal.

```sh
curl -fsS http://127.0.0.1:6011/health
```

Open the [management console](http://127.0.0.1:6011/console/) and sign in as `admin` with the value of `clever.bootstrap.admin.password` in `conf/clever.properties`.

For a smaller local heap, export `CLEVER_JVM_XMS=256m` and `CLEVER_JVM_XMX=768m` before starting Clever.

The installer defaults to PostgreSQL. For deployment, copy `conf/clever.properties.example` to a private `conf/clever.properties` and configure your database, stable signing and encryption keys, bootstrap credentials and TLS. [Deployment configuration](docs/CONFIGURATION.md)

Follow the [MCP first-request example](examples/mcp-first-request/README.md) to register a local upstream, discover its tool, and call it through Clever. It requires an additional local setting and a restart if Clever is already running.

## Run from an IDE

From the repository root, create your local IDE settings file if it does not already exist.

```sh
(
  set -eu
  umask 077
  ide_config=core/src/main/resources/clever.properties
  if [ ! -e "$ide_config" ] && [ ! -L "$ide_config" ]; then
    cp core/src/main/resources/clever-defaults.properties "$ide_config"
    chmod 600 "$ide_config"
  fi
)
```

Set the authentication, signing and bootstrap values as in the local example. Git ignores the file and Maven excludes it from the JAR. Import the root Maven project in IntelliJ IDEA or VS Code and run `mvn install` with GraalVM JDK 25. Launch `icu.funkye.clever.CleverApplication` from the `core` module with the repository root as the working directory. [IDE configuration lookup](docs/CONFIGURATION.md#ide-run-with-local-properties)

## Runtime settings

Set launcher options in a private `conf/clever.env` file with mode `600`, or in the service environment. Assignments in `conf/clever.env` take precedence over inherited environment variables. Application environment variables take precedence over `clever.properties`. The JVM launcher built from this source uses these defaults when its sizing or collector variables are unset or empty. Heap percentages account for container memory limits detected by the JVM.

| Variable | Default | Purpose |
| --- | --- | --- |
| `CLEVER_JVM_XMS` | 70% of JVM-available memory | Initial Java heap (`-Xms`) |
| `CLEVER_JVM_XMX` | 70% of JVM-available memory | Maximum Java heap (`-Xmx`) |
| `CLEVER_JVM_XSS` | `512k` | Java thread stack size (`-Xss`) |
| `CLEVER_JVM_GC` | `G1` | Choose `G1`, `Parallel`, `Serial` or `ZGC` |
| `CLEVER_HOST`, `CLEVER_PORT` | `127.0.0.1`, `6011` | Inbound bind address and TCP port |
| `CLEVER_DB_DIALECT`, `CLEVER_DB_URL`, `CLEVER_DB_USER` | `postgresql`, `jdbc:postgresql://127.0.0.1:5432/clever`, `clever` | Installed defaults. Supply `CLEVER_DB_PASSWORD` for your database. |
| `CLEVER_JWT_SECRET`, `CLEVER_ENCRYPTION_KEY`, `CLEVER_BOOTSTRAP_ADMIN_*` | Set explicitly | Signing, credential encryption and initial administrator setup |
| `CLEVER_LOG_HOME` | `$HOME/logs/clever` | Application and access logs |
| `CLEVER_JAVA` | `$JAVA_HOME/bin/java`, then Java on `PATH` if `JAVA_HOME` is unset | Override the Java 25 executable |

For example, add these settings to `conf/clever.env` and restart.

```bash
CLEVER_JVM_XMS=512m
CLEVER_JVM_XMX=1536m
CLEVER_JVM_GC=ZGC
```

[Full runtime configuration](docs/CONFIGURATION.md) · [JVM and Native launcher options](distribution/README.md#runtime-memory-settings)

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

## Benchmarks

- In [MCP run B1](docs/benchmarks/README.md#mcp-comparison), Clever reached 4,911.9 QPS for `tools/list` and 1,995.0 QPS for `tools/call`. AISIX and IBM Context Forge figures are from November.
- In the [LLM test at 100 RPS](docs/benchmarks/README.md#llm-comparison), client P99 was 22.40 ms higher through Clever than with direct calls. Published increases were 0.90 ms for LiteLLM Rust and 4.40 ms for Bifrost. We avoid rankings because setups and enabled features differed.

<details>
<summary>Benchmark evidence and measurement notes</summary>

<a id="mcp-http1-b1-2026-12-30"></a>

## Clever MCP on HTTP/1.1 · B1 (2026-12-30)

B1 was the first optimized run. Both methods completed 500,000 requests with zero errors. The two optimized runs together reached 4,849.8 QPS for list and 1,997.8 QPS for call.

| B1 method | QPS | Client mean / P99 / P99.9 (ms) | Gateway mean / P99 / P99.9 (ms) |
| --- | ---: | ---: | ---: |
| `tools/list` | 4,911.9 | 0.812 / 2.435 / 7.198 | 0.376 / 1.290 / 4.635 |
| `tools/call` | 1,995.0 | 2.004 / 5.040 / 11.018 | 0.547 / 1.244 / 3.680 |

[B1 results, both runs and measurement details](docs/benchmarks/README.md#mcp-http1-b1-2026-12-30)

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

</details>

## Distributions and license

The [distribution guide](distribution/README.md) describes the JVM and Native Image archive layouts and the checks applied to exact release candidates. The [operator guide](docs/guide/README.md) is available in five languages; the management console supports Chinese and English.

Clever-owned material is licensed under **both** [Apache License 2.0](LICENSES/Apache-2.0.txt) **AND** the [Anti-996 License 1.0 (Draft)](LICENSES/Anti-996-1.0.txt); compliance with both is required, not a license choice. See [LICENSE](LICENSE), [NOTICE](NOTICE), [licensing policy](docs/LICENSE_POLICY.md) and [third-party release integrity](docs/GA_RELEASE_LEGAL_GATE.md). Third-party dependencies retain their own terms.
