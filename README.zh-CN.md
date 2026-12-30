<div align="center">

# Clever

### 统一的 LLM、MCP 与 Agent AI 网关

在一个地方路由、保护和观察你的 AI 基础设施。

<a href="https://github.com/funky-eyes/clever/actions/workflows/graalvm-jvm.yml"><img alt="JVM build" src="https://github.com/funky-eyes/clever/actions/workflows/graalvm-jvm.yml/badge.svg?branch=main"></a> <a href="LICENSE"><img alt="Apache-2.0 AND Anti-996 1.0 Draft" src="https://img.shields.io/badge/license-Apache--2.0%20AND%20Anti--996%201.0%20%28Draft%29-blue"></a> <img alt="Java 25" src="https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&amp;logoColor=white"> <img alt="Netty" src="https://img.shields.io/badge/Netty-gateway-087f8c"> <img alt="MCP" src="https://img.shields.io/badge/MCP-tools-6750A4"> <img alt="A2A" src="https://img.shields.io/badge/A2A-agents-0066cc"> <img alt="Self-hosted" src="https://img.shields.io/badge/self--hosted-JDBC-2e7d32">

**[快速开始](#快速开始)** &nbsp; · &nbsp; **[使用文档](docs/guide/zh-CN/README.md)** &nbsp; · &nbsp; **[压测报告](docs/benchmarks/README.zh-CN.md)** &nbsp; · &nbsp; **[参与贡献](CONTRIBUTING.md)**

[English](README.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja-JP.md) · [한국어](README.ko-KR.md)

<img src="docs/images/clever-console-preview.png" alt="Clever console preview" width="920">

<sub>控制台预览 · 虚构数据，不代表后端验证</sub>

</div>

**正式版：** [0.3.42 JVM](https://github.com/funky-eyes/clever/releases/tag/0.3.42) · Java 25 · 不含 Native Image。`main` 是 0.4.0-SNAPSHOT，文档可能描述较新的能力。[发布说明](https://github.com/funky-eyes/clever/blob/0.3.42/docs/releases/0.3.42.md)。

## 用 Clever 可以做什么？

| 🔌 统一多个 MCP 服务入口 | 🤖 统一调用模型供应商 | 🛠️ 把 REST API 变成 Agent 工具 |
| --- | --- | --- |
| 将多个 MCP 端点接入同一网关，统一发现工具和管理访问权限。 | 通过 OpenAI 兼容 API 路由请求，配置故障转移与配额。 | 导入 OpenAPI 操作，通过 MCP 调用符合条件的接口。 |
| [运行示例 →](examples/mcp-first-request/README.md) | [运行示例 →](examples/llm-routing/README.md) | [运行示例 →](examples/openapi-to-mcp/README.md) |

<details>
<summary>能力总览</summary>

<a id="capabilities"></a>

## 能力总览

以下说明开发分支能力，不代表所有功能均已包含在 0.3.42 中。

| 能力 | Clever 支持的功能 |
| --- | --- |
| **MCP 网关** | 聚合上游 MCP 服务，通过 Virtual Server 暴露工具、资源和提示词。面向客户端支持 MCP `2026-07-28`，涵盖发现、Tasks 与订阅。[MCP 架构](docs/ARCHITECTURE.md#mcp-and-the-unified-catalog) |
| **Agent 与 API 接入** | 调用 A2A Agent、注册本地 HTTP 工具、导入 OpenAPI 操作。符合条件的 A2A Agent 和 unary gRPC 方法可映射为 MCP 工具。[操作指南](docs/guide/zh-CN/README.md) |
| **LLM 网关** | 支持 OpenAI 兼容的模型发现、JSON/SSE 对话、函数工具、图片输入、Embeddings 和无状态 Responses。对话模型别名可通过 Anthropic Messages 适配器连接上游。[LLM 指南](docs/llm-registry.md) |
| **管理与治理** | 在 React 控制台配置网关、Virtual Server、供应商凭证、模型别名和调用令牌。LLM 支持团队权限、按顺序故障转移、用量统计和共享配额。网关身份支持本地登录、JWT、OIDC 和角色权限。[操作指南](docs/guide/zh-CN/README.md) · [OAuth 与安全](docs/OAUTH_SECURITY.md) |
| **传输与可观测性** | 入站 HTTP/1.1、HTTP/2 和基于 QUIC 的 HTTP/3 共用路由与策略，出站 HTTP 使用 Apache HttpClient Async。提供 Prometheus 指标、日志、审计与可选 OTLP 链路追踪。[架构](docs/ARCHITECTURE.md) · [运维](docs/OPERATIONS.md) |

</details>

<a id="quick-start"></a>

## 快速开始

> **让 Agent 查库存，但不能预订** · [运行 Docker 演示](examples/docker-quickstart/README.zh-CN.md)
>
> 用 JVM 正式包导入 OpenAPI 示例并验证只读访问。首次运行会在本机构建镜像。

准备受支持的 POSIX 主机和 Java 25 运行环境。0.3.42 JVM 正式版使用 GraalVM JDK 25.4 系列构建和验证。下方本机示例使用 OpenSSL 生成初始登录凭据。

### 1. 下载、校验并解压 JVM 安装包

从 [0.3.42 Release](https://github.com/funky-eyes/clever/releases/tag/0.3.42) 下载 `clever-0.3.42-jvm.tar.gz`、`jvm-checksums.sha256` 和 `jvm-build-provenance.json`，并放在同一目录。安装包内含 `lib/clever-core.jar`。从源码开发构建请参见[发行包指南](distribution/README.md)。

```bash
sha256sum -c jvm-checksums.sha256
```

在 macOS 上使用 `shasum -a 256 -c jvm-checksums.sha256`。两个文件均校验通过后再解包。

```sh
tar -xzf clever-0.3.42-jvm.tar.gz
cd clever-0.3.42-jvm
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

保存 `conf/clever.properties` 后，在解压得到的安装目录 `clever-0.3.42-jvm/` 下运行以下命令。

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

- [当前实现状态与待完成的 GA 验收](docs/CURRENT_STATE.md)
- [架构与协议约定](docs/ARCHITECTURE.md)
- [运行时配置](docs/CONFIGURATION.md), [OAuth/安全](docs/OAUTH_SECURITY.md) & [存储](docs/STORAGE.md)
- [运维与可观测性](docs/OPERATIONS.md), [Workload 身份传播](docs/WORKLOAD_IDENTITY_PROPAGATION.md) & [通知 outbox 性能证据](docs/NOTIFICATION_OUTBOX_PERFORMANCE.md)
- [Native Image 工程](docs/NATIVE_IMAGE.md), [JVM GA](docs/jvm-ga.md) & [Native GA](docs/release-candidate.md)
- [ContextForge 兼容范围](docs/COMPATIBILITY.md) & [历史开发归档](docs/archive/development-history.md)

贡献者与 Agent 的约束请阅读 [AGENTS.md](AGENTS.md)。发布候选必须以**精确提交及其实际打包二进制产物**为对象通过检查；仅单元测试通过不代表正式 GA。

## 压测报告

- [MCP 复测 B1](docs/benchmarks/README.zh-CN.md#mcp-comparison) 中，Clever 的 `tools/list` 和 `tools/call` 分别达到 4,911.9 和 1,995.0 QPS。AISIX 和 IBM Context Forge 沿用 11 月的实测数据。
- [LLM 压测（100 RPS）](docs/benchmarks/README.zh-CN.md#llm-comparison)中，经 Clever 转发的客户端 P99 比直连高 22.40 ms。LiteLLM Rust 和 Bifrost 的公开增量分别为 0.90 和 4.40 ms。测试环境和功能开关不同，结果仅供参考，不作排名。

<details>
<summary>性能测试证据与测量说明</summary>

<a id="mcp-http1-b1-2026-12-30"></a>

## Clever MCP HTTP/1.1 复测 · B1（2026-12-30）

B1 为优化后首轮，两个方法各完成 50 万笔，零错误。合并优化后的两轮，list 为 4,849.8 QPS，call 为 1,997.8 QPS。

| B1 方法 | QPS | 客户端均值 / P99 / P99.9（ms） | 网关自身均值 / P99 / P99.9（ms） |
| --- | ---: | ---: | ---: |
| `tools/list` | 4,911.9 | 0.812 / 2.435 / 7.198 | 0.376 / 1.290 / 4.635 |
| `tools/call` | 1,995.0 | 2.004 / 5.040 / 11.018 | 0.547 / 1.244 / 3.680 |

[B1 单轮、两轮合并结果与测量口径](docs/benchmarks/README.zh-CN.md#mcp-http1-b1-2026-12-30)

<a id="mcp-ha-soak-2026-11-29"></a>

## Clever MCP 一小时 HTTP/2 长稳压测（2026-11-29）

list 和 call 分别按 2,000 QPS 调度一小时，14,398,953 次已投递请求全部返回有效响应，负载器记录 1,047 次计划请求未发出。两副本的 1,078 次状态采样均为 Ready，零重启、零 OOM。

**压测链路。** Java 负载器 → HTTP/2 h2c → Gateway ClusterIP（6011）→ 分布在不同节点的两个 Clever 副本。`tools/call` 再经上游 ClusterIP（18081）访问两个 Spring AI 副本。两个 Gateway 共享 PostgreSQL 16。

**试压机和配额。** k3s 使用三台共享节点，每台为 4 vCPU、约 7.5 GiB 内存。试压机为 Xeon Silver 4114，负载器 Pod 限额 4 CPU / 1,536 MiB，与一个上游副本和 PostgreSQL 同节点。每个 Gateway 和上游 Pod 限额均为 2 CPU / 2 GiB，使用 GraalVM JDK 25、ZGC 和 1,300 MiB 堆。

![HTTP/2 每分钟吞吐、客户端延迟、Gateway CPU、内存、CFS 限流和 Ready 状态曲线](docs/images/benchmarks/mcp-ha-soak-2026-11-29.png)

| 方法 | 有效 / 计划 | QPS | 平均 RT | P99 | P99.9 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `tools/list` | 7,199,479 / 7,200,000 | 1,999.855 | 1.428 ms | 8.703 ms | 25.899 ms |
| `tools/call` | 7,199,474 / 7,200,000 | 1,999.854 | 2.865 ms | 15.988 ms | 67.863 ms |

[完整长稳报告与测量口径](docs/benchmarks/README.zh-CN.md#mcp-ha-soak-2026-11-29) · [长稳拓扑与资源配置](docs/benchmarks/README.zh-CN.md#mcp-ha-soak-topology)

<a id="java-comparison-500k"></a>

## MCP 网关对比 · Java benchmark 50 万次复测

三款网关使用同一个 Reactor Netty 1.3.7 Java benchmark，通过 HTTP/1.1 四并发闭环。Clever 和 AISIX 的 list、call 各测 50 万次。每轮先各预热 15,000 次 list、call，等待 5 秒。三款网关均展示来自同一 Spring AI 上游的四个对应工具。

Context Forge 在本配置下吞吐过低，因此缩短了原定的 50 万次测量。list 正式测 5 万次，43.49 QPS。call 补测 1 万次，33.72 QPS。

**压测链路。** Java 负载器、受测 Gateway、Spring AI 上游分别部署在三台节点。负载器以 HTTP/1.1 访问各产品的 ClusterIP。`tools/call` 从 Clever 直连上游 Pod，从 AISIX 和 Context Forge 经上游 ClusterIP 到同一 Spring AI 服务。

**Pod 限额。** 试压机为 Xeon E5-2630 v4，负载器 Pod 限额 4 CPU / 1 GiB，三个产品均用单个 Gateway Pod，限额 2 CPU / 4 GiB。上游为 2 CPU / 2 GiB。

![MCP 网关对比 · Java benchmark 50 万次复测](docs/images/benchmarks/mcp-java-comparison-500k.png)

| 产品 / 版本 | 方法 | 成功 / 错误 | QPS | 平均 RT / P99 / P99.9 |
| --- | --- | ---: | ---: | ---: |
| Clever 87adbaeb | `tools/list` | 500,000 / 0 | 5,124.5 | 0.776 / 1.720 / 7.495 ms |
| Clever 87adbaeb | `tools/call` | 500,000 / 0 | 1,973.2 | 2.024 / 7.541 / 15.375 ms |
| AISIX 1.11.0 | `tools/list` | 500,000 / 0 | 1,337.2 | 2.990 / 9.290 / 18.309 ms |
| AISIX 1.11.0 | `tools/call` | 500,000 / 0 | 1,480.0 | 2.580 / 7.501 / 14.717 ms |
| IBM Context Forge v1.1.1 | `tools/list` | 49,998 / 2 | 43.5 | 91.947 / 421.880 / 542.067 ms |
| IBM Context Forge v1.1.1 | `tools/call` | 10,000 / 0 | 33.7 | 99.971 / 516.938 / 713.965 ms |

本轮 Clever 的 list 吞吐是 AISIX 的 3.83 倍，call 为 1.33 倍。AISIX 的容器内存更低，call 的 P99 和 P99.9 略低。相比上一轮 Clever HTTP/1.1 Java 测试，本轮 list QPS 高 3.3%，call QPS 低 5.9%。

[完整对比、Clever 历史 Java 数据与测量口径](docs/benchmarks/README.zh-CN.md#java-comparison-500k) · [对比拓扑与资源配置](docs/benchmarks/README.zh-CN.md#java-comparison-topology) · [11 月 25 日历史对比](docs/benchmarks/README.zh-CN.md#earlier-comparison)

### Clever ZGC 只设置最大堆的对照复测

这轮 HTTP/1.1 复测只改 Gateway 的 `-Xms`。每组以 4 并发分别测 50 万次 list 和 call。表中为 QPS / 容器平均内存（MiB）。AISIX 列沿用原对比数据。

| 方法 | Clever · 固定堆 | Clever · 省略 `-Xms` | AISIX 1.11.0 · 原对比 |
| --- | ---: | ---: | ---: |
| `tools/list` | 4,919.4 / 1,622 | 4,674.9 / 1,543 | 1,337.2 / 52 |
| `tools/call` | 1,722.5 / 1,626 | 1,578.2 / 1,538 | 1,480.0 / 53 |

省略 `-Xms` 后，与固定堆相比，本轮 Clever 容器平均内存下降 4.9%（list）和 5.4%（call），同轮吞吐分别下降 5.0% 和 8.4%。 [完整 ZGC 复测，包括延迟、CPU 和堆采样](docs/benchmarks/README.zh-CN.md#clever-zgc-xms-ab)

### 仅设置最大堆时的 G1 与 ZGC 对照

两组都只指定 `-Xmx1300m`，省略 `-Xms`。同批 HTTP/1.1 复测以 4 并发对每种方法各测 50 万次，零错误。表中为 QPS / 容器平均内存（MiB）/ P99.9（ms）。

| 方法 | G1 | ZGC |
| --- | ---: | ---: |
| `tools/list` | 4,998.5 / 400 / 7.724 | 4,469.1 / 1,545 / 10.781 |
| `tools/call` | 2,177.9 / 415 / 22.825 | 2,141.8 / 1,543 / 24.802 |

以 ZGC 为基准，G1 的平均容器内存变化为 -74.1%（list）和 -73.1%（call），吞吐变化为 +11.8% 和 +1.7%。 [完整 G1 与 ZGC 复测](docs/benchmarks/README.zh-CN.md#clever-g1-zgc-xmx)

</details>

## 发行包与许可证

[发行包指南](distribution/README.md)说明 JVM 与 Native Image 的压缩包结构及精确候选产物的校验方式。[中文部署与使用指南](docs/guide/zh-CN/README.md)已提供，操作指南另有英文、繁体中文、日文和韩文版本；管理控制台 UI 目前只支持简体中文和英文。

Clever 自有代码同时适用 [Apache License 2.0](LICENSES/Apache-2.0.txt) **AND** [Anti-996 License 1.0（草案）](LICENSES/Anti-996-1.0.txt)，**必须同时遵守两份条款，并非二选一**。详见 [LICENSE](LICENSE)、[NOTICE](NOTICE)、[授权政策](docs/LICENSE_POLICY.md)和[第三方发布完整性要求](docs/GA_RELEASE_LEGAL_GATE.md)。第三方依赖仍按各自许可证授权。
