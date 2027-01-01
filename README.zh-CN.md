<div align="center">

# Clever

### 统一的 LLM、MCP 与 Agent AI 网关

在一个地方路由、保护和观察你的 AI 基础设施。

<a href="https://github.com/funky-eyes/clever/actions/workflows/graalvm-jvm.yml"><img alt="JVM build" src="https://github.com/funky-eyes/clever/actions/workflows/graalvm-jvm.yml/badge.svg?branch=main"></a> <a href="LICENSE"><img alt="Apache-2.0 AND Anti-996 1.0 Draft" src="https://img.shields.io/badge/license-Apache--2.0%20AND%20Anti--996%201.0%20%28Draft%29-blue"></a> <img alt="Java 25" src="https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&amp;logoColor=white"> <img alt="Netty" src="https://img.shields.io/badge/Netty-gateway-087f8c"> <img alt="MCP" src="https://img.shields.io/badge/MCP-tools-6750A4"> <img alt="A2A" src="https://img.shields.io/badge/A2A-agents-0066cc"> <img alt="Self-hosted" src="https://img.shields.io/badge/self--hosted-JDBC-2e7d32">

**[快速开始](#快速开始)** &nbsp; · &nbsp; **[使用文档](docs/guide/zh-CN/README.md)** &nbsp; · &nbsp; **[压测报告](docs/benchmarks/README.zh-CN.md)** &nbsp; · &nbsp; **[参与贡献](CONTRIBUTING.md)**

[English](README.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja-JP.md) · [한국어](README.ko-KR.md)

**[模型路由](docs/guide/zh-CN/console.md#models)** · **[MCP 与智能体](docs/guide/zh-CN/console.md#mcp)** · **[用 Docker 体验，无需模型密钥](examples/docker-quickstart/README.zh-CN.md)**

<a href="docs/guide/zh-CN/console.md"><img src="docs/guide/images/start.png" alt="从模型、MCP 服务或 REST API 开始" width="920"></a>

<sub>控制台预览 · 虚构数据，不代表后端验证</sub>

</div>

[控制台图解](docs/guide/zh-CN/console.md) · [升级到 0.4.0](docs/releases/0.4.0.md)

<details>
<summary>MCP 服务、模型故障切换与团队预算</summary>

**从已注册的 MCP 服务发现工具**

[![从已注册的 MCP 服务发现工具](docs/guide/images/gateways.png)](docs/guide/zh-CN/console.md#mcp)

**主供应商限流后切换至备用供应商**

[![主供应商限流后切换至备用供应商](docs/guide/images/llm-explain.png)](docs/guide/zh-CN/console.md#models)

**团队费用、预留金额与剩余预算**

[![团队费用、预留金额与剩余预算](docs/guide/images/llm-budget.png)](docs/guide/zh-CN/console.md#budget)

</details>

**Clever 0.4.0 JVM · 发布预览** · Linux / macOS / Windows · GraalVM JDK 25 · [发布说明](docs/releases/0.4.0.md)

[LLM 记账](docs/llm-replica-contract.md#choose-a-billing-topology)默认使用 `memory`，只允许一个网关接收推理流量。多活时，在每个实例设置 `CLEVER_LLM_ACCOUNTING_MODE=database` 并连接同一可写主库，即可共享每分钟 Token 额度（TPM）、每日 Token 额度和预算预留。每分钟请求数（RPM）、条件限流和并发上限仍按实例计算。

## 用 Clever 可以做什么？

| 🔌 统一多个 MCP 服务入口 | 🤖 统一调用模型供应商 | 🛠️ 把 REST API 变成 Agent 工具 |
| --- | --- | --- |
| 将多个 MCP 端点接入同一网关，统一发现工具和管理访问权限。 | 通过 OpenAI 兼容 API 路由请求，配置故障转移与配额。 | 导入 OpenAPI 操作，通过 MCP 调用符合条件的接口。 |
| [运行示例 →](examples/mcp-first-request/README.md) | [运行示例 →](examples/llm-routing/README.md) | [运行示例 →](examples/openapi-to-mcp/README.md) |

<details>
<summary>能力总览</summary>

<a id="capabilities"></a>

## 能力总览

| 能力 | Clever 支持的功能 |
| --- | --- |
| **MCP 网关** | 聚合上游 MCP 服务，通过 Virtual Server 暴露工具、资源和提示词。面向客户端支持 MCP `2026-07-28`，涵盖发现、Tasks 与订阅。[MCP 架构](docs/ARCHITECTURE.md#mcp-and-the-unified-catalog) |
| **Agent 与 API 接入** | 调用 A2A Agent、注册本地 HTTP 工具、导入 OpenAPI 操作。符合条件的 A2A Agent 和 unary gRPC 方法可映射为 MCP 工具。[操作指南](docs/guide/zh-CN/README.md) |
| **LLM 网关** | 支持 OpenAI 兼容的模型发现、JSON/SSE 对话、函数工具、图片输入、Embeddings 和无状态 Responses。对话模型别名可通过 Anthropic Messages 适配器连接上游。[LLM 指南](docs/llm-registry.md) |
| **管理与治理** | 在 React 控制台配置网关、Virtual Server、供应商凭证、模型别名和调用令牌。LLM 支持团队权限、按顺序故障转移、用量统计和配额管理。网关身份支持本地登录、JWT、OIDC 和角色权限。[操作指南](docs/guide/zh-CN/README.md) · [OAuth 与安全](docs/OAUTH_SECURITY.md) |
| **传输与可观测性** | 入站 HTTP/1.1、HTTP/2 和基于 QUIC 的 HTTP/3 共用路由与策略，出站 HTTP 使用 Apache HttpClient Async。提供 Prometheus 指标、日志、审计与可选 OTLP 链路追踪。[架构](docs/ARCHITECTURE.md) · [运维](docs/OPERATIONS.md) |

</details>

<a id="quick-start"></a>

## 快速开始

> **让 Agent 查库存，但不能预订** · [运行 Docker 演示](examples/docker-quickstart/README.zh-CN.md)
>
> 导入 OpenAPI 示例并验证只读访问。Docker 默认用脚本锁定的已发布 JVM 包在本机构建镜像。预览 0.4.0 时，请使用 `--candidate` 并提供本地候选包及已核验的 SHA-256 校验值。

准备 GraalVM JDK 25。以下命令适用于 Linux 和 macOS，使用 OpenSSL 生成初始登录凭据。

从 RC1 的下一版候选开始，Linux、macOS 和 Windows 共用一个 JVM 包。macOS 用 `shasum -a 256 -c jvm-checksums.sha256` 校验。Windows 请按 [PowerShell 安装步骤](distribution/README.md#windows) 操作，用 `.\bin\clever.cmd run` 启动。两个入口都支持 `start`、`status`、`restart` 和 `stop`。

### 1. 下载、校验并解压 JVM 安装包

0.4.0 正式发布后，从 [GitHub Releases](https://github.com/funky-eyes/clever/releases) 的 0.4.0 条目下载以下四个文件，放入同一目录。发布前体验请使用同一次已验证的 0.4.0 候选构建产物。

- `clever-0.4.0-jvm.tar.gz`
- `clever-core-0.4.0.jar`
- `jvm-candidate.txt`
- `jvm-checksums.sha256`

[从源码构建开发版安装包](distribution/README.md#build-an-installation-archive-with-maven)

```bash
sha256sum -c jvm-checksums.sha256
```

三项校验全部通过后，核对 `jvm-candidate.txt` 中的版本、提交和源码树，再解压安装包。

```sh
tar -xzf clever-0.4.0-jvm.tar.gz
cd clever-0.4.0-jvm
```

<a id="配置并在本机运行"></a>

### 2. 创建本机配置

为全新安装生成私有的 `conf/clever.properties`。本例仅监听回环地址，使用 `data/` 下的 H2 文件数据库，并用 OpenSSL 生成凭据。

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

### 3. 启动 Clever 并检查健康状态

保存 `conf/clever.properties` 后，在解压得到的安装目录 `clever-0.4.0-jvm/` 下运行以下命令。

```sh
./bin/clever run
```

Clever 会在前台运行。保持当前终端打开，再用另一个终端检查健康状态。

```sh
curl -fsS http://127.0.0.1:6011/health
```

打开[管理控制台](http://127.0.0.1:6011/console/)，使用 `admin` 和 `conf/clever.properties` 中的 `clever.bootstrap.admin.password` 登录。

如需为本机运行分配更小的堆，可在启动前导出环境变量 `CLEVER_JVM_XMS=256m` 和 `CLEVER_JVM_XMX=768m`。

安装包默认使用 PostgreSQL。部署时将 `conf/clever.properties.example` 复制为私有的 `conf/clever.properties`，配置数据库、固定的签名和加密密钥、初始管理员凭据及 TLS。[部署配置](docs/CONFIGURATION.md)

可通过 [MCP 首次请求示例](examples/mcp-first-request/README.md)注册本机上游、发现工具并通过 Clever 调用。示例需要额外的本机配置；如果 Clever 已启动，请修改配置后重启。

## 从 IDE 运行

在仓库根目录下创建本地 IDE 配置文件。已有同名配置时继续使用该文件。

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

按上方示例设置认证、签名密钥和初始管理员凭据。Git 会忽略此文件，Maven 打包时也会排除它。在 IntelliJ IDEA 或 VS Code 中导入根 Maven 项目，使用 GraalVM JDK 25 执行 `mvn install`，然后以仓库根目录为工作目录，从 `core` 模块启动 `icu.funkye.clever.CleverApplication`。[IDE 配置查找顺序](docs/CONFIGURATION.md#ide-run-with-local-properties)

## 运行参数

可在权限为 `600` 的私有 `conf/clever.env` 或服务环境中设置启动参数。`conf/clever.env` 中的赋值优先于继承的环境变量，应用读取的环境变量优先于 `clever.properties`。使用本仓库源码构建的安装包中，JVM 堆、线程栈和 GC 变量为空或未设置时，启动脚本使用下列默认值。堆大小按 JVM 识别到的可用内存计算，并考虑容器内存上限。

| 环境变量 | 默认值 | 用途 |
| --- | --- | --- |
| `CLEVER_JVM_XMS` | JVM 可用内存的 70% | 初始堆大小（`-Xms`） |
| `CLEVER_JVM_XMX` | JVM 可用内存的 70% | 最大堆大小（`-Xmx`） |
| `CLEVER_JVM_XSS` | `512k` | Java 线程栈大小（`-Xss`） |
| `CLEVER_JVM_GC` | `G1` | 可选 `G1`、`Parallel`、`Serial` 或 `ZGC` |
| `CLEVER_HOST`、`CLEVER_PORT` | `127.0.0.1`、`6011` | 入站监听地址和 TCP 端口 |
| `CLEVER_DB_DIALECT`、`CLEVER_DB_URL`、`CLEVER_DB_USER` | `postgresql`、`jdbc:postgresql://127.0.0.1:5432/clever`、`clever` | 发行包默认数据库设置。按实际数据库设置 `CLEVER_DB_PASSWORD`。 |
| `CLEVER_JWT_SECRET`、`CLEVER_ENCRYPTION_KEY`、`CLEVER_BOOTSTRAP_ADMIN_*` | 请显式设置 | 签名、凭证加密和首次创建管理员 |
| `CLEVER_LOG_HOME` | `$HOME/logs/clever` | 应用日志和访问日志目录 |
| `CLEVER_JAVA` | `$JAVA_HOME/bin/java`，未设置 `JAVA_HOME` 时从 `PATH` 查找 | 显式指定 Java 25 可执行文件 |

例如，将下列配置加入 `conf/clever.env`，然后重启服务。

```bash
CLEVER_JVM_XMS=512m
CLEVER_JVM_XMX=1536m
CLEVER_JVM_GC=ZGC
```

[完整运行配置](docs/CONFIGURATION.md) · [JVM 与 Native 启动参数](distribution/README.md#runtime-memory-settings)

## 仓库包含哪些模块？

| Module | 职责 |
| --- | --- |
| `dependencies/` | 集中管理并锁定 Maven 依赖版本 |
| `core/` | Netty HTTP/1.1、HTTP/2、HTTP/3；MCP/REST/A2A/gRPC 适配器；认证、JDBC 持久化、插件与可观测性 |
| `console/` | 基于 React/TypeScript/Vite 的管理控制台，由 Maven 打包 |

核心设计：Netty I/O 将受限的不可变请求交给 Java 虚拟线程执行业务逻辑；HTTP/3 与 HTTP/1.1、HTTP/2 共用路由与策略。数据面包含无状态 MCP 请求、由 JDBC 持久化的 Tasks 与订阅、Virtual Servers 及受管控的上游访问。当前版本的 gRPC 转 MCP Tool 映射**仅支持 unary（单次请求/响应）**。

## 文档

**从 [docs/README.zh-CN.md](docs/README.zh-CN.md) 开始阅读**，查看项目文档导航和维护规则。深入的技术规范目前以链接指向的英文原文为准。

- [架构与协议约定](docs/ARCHITECTURE.md)
- [运行时配置](docs/CONFIGURATION.md), [OAuth/安全](docs/OAUTH_SECURITY.md) & [存储](docs/STORAGE.md)
- [运维与可观测性](docs/OPERATIONS.md), [Workload 身份传播](docs/WORKLOAD_IDENTITY_PROPAGATION.md) & [通知 outbox 性能证据](docs/NOTIFICATION_OUTBOX_PERFORMANCE.md)
- [Native Image 工程](docs/NATIVE_IMAGE.md), [JVM GA](docs/jvm-ga.md) & [Native GA](docs/release-candidate.md)
- [ContextForge 兼容范围](docs/COMPATIBILITY.md)

贡献者与 Agent 的约束请阅读 [AGENTS.md](AGENTS.md)。发布候选必须以**精确提交及其实际打包二进制产物**为对象通过检查；仅单元测试通过不代表正式 GA。

## 压测报告

- [MCP 性能](docs/benchmarks/README.zh-CN.md#mcp-comparison)　HTTP/1.1 四并发下，Clever 的 `tools/list` 达到 **4,911.9 QPS**，`tools/call` 达到 **1,995.0 QPS**。
- [LLM 性能](docs/benchmarks/README.zh-CN.md#llm-comparison)　100 RPS 下，Clever 相比直连的客户端延迟增量为 **P50 3.29 ms、P99 22.40 ms**。

## 发行包与许可证

[发行包指南](distribution/README.md)说明 JVM 与 Native Image 的压缩包结构及精确候选产物的校验方式。[中文部署与使用指南](docs/guide/zh-CN/README.md)已提供，操作指南另有英文、繁体中文、日文和韩文版本；管理控制台 UI 目前只支持简体中文和英文。

Clever 自有代码同时适用 [Apache License 2.0](LICENSES/Apache-2.0.txt) **AND** [Anti-996 License 1.0（草案）](LICENSES/Anti-996-1.0.txt)，**必须同时遵守两份条款，并非二选一**。详见 [LICENSE](LICENSE)、[NOTICE](NOTICE)、[授权政策](docs/LICENSE_POLICY.md)和[第三方发布完整性要求](docs/GA_RELEASE_LEGAL_GATE.md)。第三方依赖仍按各自许可证授权。
