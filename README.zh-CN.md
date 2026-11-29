# Clever

**语言:** [English](README.md) | [简体中文](README.zh-CN.md) | [한국어](README.ko-KR.md) | [日本語](README.ja-JP.md)

Clever 是基于 Java 25 / Netty 的 AI 与 MCP 网关，控制面由 JDBC 支持，数据面采用 MCP `2026-07-28` 协议。它面向类似 ContextForge 的网关场景设计，运行时不依赖 Redis。

**发布状态：** 当前开发版本为 `0.3.42-SNAPSHOT`，本源代码树**尚未声明正式 GA**。发布候选会冻结为不含 `-SNAPSHOT` 的版本，并须分别通过精确产物的 JVM 与 Native Image 验收；参见[当前状态](docs/CURRENT_STATE.md)和[发布与验证](docs/README.zh-CN.md#发布与验证)。

## 快速开始

使用 **GraalVM JDK 25**（CI 使用 GraalVM 25.4 系列）和 Maven；Maven 多模块工程使用 `--release 25` 编译。

如需免去每次启动前导出变量，可将 `distribution/conf/clever.properties.example` 复制为工作目录下的 `clever.properties`，填写 `clever.jwt.secret`、`clever.bootstrap.admin.username` 和 `clever.bootstrap.admin.password`。环境变量优先于文件配置。

```bash
mvn clean test
mvn clean package
java -jar core/target/clever-core-0.3.42-SNAPSHOT.jar
```

只运行后端时，可以在 IDE 中以仓库根目录为工作目录，直接启动 `icu.funkye.clever.CleverApplication`。缺少前端构建产物时，后端照常运行，`/console/` 返回 HTTP 404。`mvn package` 会自动执行 npm 构建，并将控制台打包进 JAR。

零配置的 H2 数据库**仅用于开发环境**。实际部署必须明确配置数据库、加密密钥、认证凭证和 TLS；请阅读[配置](docs/CONFIGURATION.md)和[存储](docs/STORAGE.md)。不要将开发实例直接暴露为生产服务。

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

## 发行包与许可证

[发行包指南](distribution/README.md)说明 JVM 与 Native Image 的压缩包结构及精确候选产物的校验方式。[中文部署与使用指南](docs/guide/zh-CN/README.md)已提供，操作指南另有英文、繁体中文、日文和韩文版本；管理控制台 UI 目前只支持简体中文和英文。

Clever 自有代码同时适用 [Apache License 2.0](LICENSES/Apache-2.0.txt) **AND** [Anti-996 License 1.0（草案）](LICENSES/Anti-996-1.0.txt)，**必须同时遵守两份条款，并非二选一**。详见 [LICENSE](LICENSE)、[NOTICE](NOTICE)、[授权政策](docs/LICENSE_POLICY.md)和[第三方发布完整性要求](docs/GA_RELEASE_LEGAL_GATE.md)。第三方依赖仍按各自许可证授权。
