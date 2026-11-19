# Clever

**语言:** [English](README.md) | [简体中文](README.zh-CN.md) | [한국어](README.ko-KR.md) | [日本語](README.ja-JP.md)

Clever 是基于 Java 25 / Netty 的 AI 与 MCP 网关，控制面由 JDBC 支持，数据面采用 MCP `2026-07-28` 协议。它面向类似 ContextForge 的网关场景设计，运行时不依赖 Redis。

**发布状态：** `0.3.42` 源代码树仍是开发/发布候选基线，**尚未声明正式 GA**。JVM JAR 与 Native Image 必须分别针对精确候选构建产物完成独立验收；参见[当前状态](docs/CURRENT_STATE.md)和[发布与验证](docs/README.zh-CN.md#发布与验证)。

## 快速开始

使用 **GraalVM JDK 25**（CI 使用 GraalVM 25.4 系列）和 Maven；Maven 多模块工程使用 `--release 25` 编译。

如需免去每次启动前导出变量，可将 `distribution/conf/clever.properties.example` 复制为工作目录下的 `application.properties`，填写 `clever.jwt.secret`、`clever.bootstrap.admin.username` 和 `clever.bootstrap.admin.password`。环境变量优先于文件配置。

```bash
mvn clean test
mvn clean package
java -jar core/target/clever-core-0.3.42.jar
```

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

## 发行包与许可证

[发行包指南](distribution/README.md)说明 JVM 与 Native Image 的压缩包结构及精确候选产物的校验方式。[中文部署与使用指南](docs/guide/zh-CN/README.md)已提供，操作指南另有英文、繁体中文、日文和韩文版本；管理控制台 UI 目前只支持简体中文和英文。

Clever 自有代码同时适用 [Apache License 2.0](LICENSES/Apache-2.0.txt) **AND** [Anti-996 License 1.0（草案）](LICENSES/Anti-996-1.0.txt)，**必须同时遵守两份条款，并非二选一**。详见 [LICENSE](LICENSE)、[NOTICE](NOTICE)、[授权政策](docs/LICENSE_POLICY.md)和[第三方发布完整性要求](docs/GA_RELEASE_LEGAL_GATE.md)。第三方依赖仍按各自许可证授权。
