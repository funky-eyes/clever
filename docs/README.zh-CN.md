# Clever 文档

**语言:** [English](README.md) | [简体中文](README.zh-CN.md) | [한국어](README.ko-KR.md) | [日本語](README.ja-JP.md)

**项目概览：** [README](../README.zh-CN.md)。

**授权方式：** [Apache-2.0 AND Anti-996](LICENSE_POLICY.md) — Clever 自有代码必须同时遵守两份许可；参见 [LICENSE](../LICENSE)。

## 建议阅读顺序

| 需求 | 权威文档 |
| --- | --- |
| 组件架构和协议设计 | [ARCHITECTURE.md](ARCHITECTURE.md) |
| 生产配置与示例 | [CONFIGURATION.md](CONFIGURATION.md) |
| OAuth、OIDC 与出站网络信任策略 | [OAUTH_SECURITY.md](OAUTH_SECURITY.md) |
| 数据库后端与持久化 Task 状态 | [STORAGE.md](STORAGE.md) |
| 委托 Workload 身份与审计 | [WORKLOAD_IDENTITY_PROPAGATION.md](WORKLOAD_IDENTITY_PROPAGATION.md) |
| 指标、链路追踪与审计保留策略 | [OPERATIONS.md](OPERATIONS.md) |
| 通知 outbox 性能决策依据 | [NOTIFICATION_OUTBOX_PERFORMANCE.md](NOTIFICATION_OUTBOX_PERFORMANCE.md) |
| ContextForge 对比（不代表兼容性认证） | [COMPATIBILITY.md](COMPATIBILITY.md) |
| AISIX OSS LLM 迁移检查与验证证据 | [源码对照表](llm-aisix-matrix/README.md) |
| Native Image 工程约束 | [NATIVE_IMAGE.md](NATIVE_IMAGE.md) |

## 发布与验证

- [JVM GA 验收手册](jvm-ga.md) — GraalVM 25 shaded JAR，针对精确候选产物提供独立验收证据。
- [Native Image GA 验收手册](release-candidate.md) — 针对 Native 二进制与 QUIC/HTTP/3 运行时的独立严格门禁。
- [Agent/贡献者规则](../AGENTS.md) — 保留在仓库根目录，供项目 Agent 直接读取。

## 其他集成指南

- [优先 JVM 的主线开发计划](development/MAINLINE.md)
- [发行包与启动器](../distribution/README.md), [简体中文操作指南](guide/zh-CN/README.md), [第三方依赖发行完整性](GA_RELEASE_LEGAL_GATE.md).
- [JVM 负载测试证据](JVM_LOAD_EVIDENCE.md)
- [MCP 数据面](MCP_DATA_PLANE_DESIGN_REVIEW.md)与[跨提供方关联设计](SERVER_ASSOCIATION_PROVIDER_FENCE_DESIGN.md)
- [MCP 与 LLM 压测报告](benchmarks/README.zh-CN.md)与[压测操作指南](../benchmark/README.md)
- 操作与范围细节：[指标](GATEWAY_METRICS.md)、[快照影子模式](snapshot-shadow.md)、[控制台验收](CONSOLE_PARITY_STATUS.md)、[外部 Bearer 方案](architecture/external-bearer-auth-profiles.md)。

## 文档维护标准

1. **以代码和工作流为准。** `pom.xml`、`CleverConfig.java`、生产代码和 `.github/workflows/` 才是检出提交的实际实现依据。功能、配置、版本或发布门禁发生变化时，**同一个 PR** 必须同步更新相应文档。
2. **不推测测试通过或 GA 状态。** 明确区分*已在源码实现*、*有测试覆盖*、*在精确 SHA 上通过*、*待合并 PR*、*已正式 GA*。静态测试通过不代表 Native 运行时已通过；未合并 PR 的功能不属于 `main`。
3. **每项信息只维护一份。** 命令与配置写在 CONFIGURATION，架构写在 ARCHITECTURE，验收要求写在对应发布手册。其他页面引用原文。
4. **通过 Git 历史查阅旧版本。** 项目文档中不存放每日进度、补丁和工作树恢复记录。
5. **保证可审阅性。** 章节短小、引用明确的源文件/测试、使用相对 Markdown 链接，不提交凭证或环境专属秘密。优先修改权威文档，不创建第二份相互冲突的规范。
6. **同步维护 README 四语译本。** 根目录 README 和本导航各提供英文、简体中文、韩文、日文版本；英文源文修改时在同一 PR 更新翻译、语言切换链接、命令、版本、链接目标和 GA 限定。只翻译入口，不复制底层英文技术规范。

**验证结果请以对应候选提交的工作流记录为准。**
