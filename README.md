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

- [MCP benchmarks](docs/benchmarks/README.md#mcp-comparison)　With four concurrent HTTP/1.1 requests, Clever served **4,911.9 QPS** for `tools/list` and **1,995.0 QPS** for `tools/call`.
- [LLM benchmarks](docs/benchmarks/README.md#llm-comparison)　At 100 RPS, Clever added **22.40 ms** at the client’s P99. Its internal P99 excluding upstream time was **8.829 ms**.

## Distributions and license

The [distribution guide](distribution/README.md) describes the JVM and Native Image archive layouts and the checks applied to exact release candidates. The [operator guide](docs/guide/README.md) is available in five languages; the management console supports Chinese and English.

Clever-owned material is licensed under **both** [Apache License 2.0](LICENSES/Apache-2.0.txt) **AND** the [Anti-996 License 1.0 (Draft)](LICENSES/Anti-996-1.0.txt); compliance with both is required, not a license choice. See [LICENSE](LICENSE), [NOTICE](NOTICE), [licensing policy](docs/LICENSE_POLICY.md) and [third-party release integrity](docs/GA_RELEASE_LEGAL_GATE.md). Third-party dependencies retain their own terms.
