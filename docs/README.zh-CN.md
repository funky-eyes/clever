# Clever 文档

**语言:** [English](README.md) | [简体中文](README.zh-CN.md) | [한국어](README.ko-KR.md) | [日本語](README.ja-JP.md)

**项目概览：** [README](../README.zh-CN.md)。

**授权方式：** [Apache-2.0 AND Anti-996](LICENSE_POLICY.md) — Clever 自有代码必须同时遵守两份许可；参见 [LICENSE](../LICENSE)。

这里是当前项目文档的**统一导航入口**。仓库根目录只保留 `README.md`、其 `README.<locale>.md` 译本及 `AGENTS.md` 等持续维护的 Markdown 入口。旧的每日开发记录、工作树恢复清单和补丁转储已经摘要归档到[开发历史](archive/development-history.md)，不作为当前技术规范。

## 建议阅读顺序

| 需求 | 权威文档 |
| --- | --- |
| 历史源码评估（2026-11-15）及验证边界 | [CURRENT_STATE.md](CURRENT_STATE.md) |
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
- [历史开发时间线](archive/development-history.md) — 已归档的设计决策与源码恢复背景，**不是当前 QA 报告**。
- [Agent/贡献者规则](../AGENTS.md) — 保留在仓库根目录，供项目 Agent 直接读取。

## 其他集成指南

- [架构总览与评审](architecture/OVERVIEW.md) / [优先 JVM 的主线开发计划](development/MAINLINE.md).
- [发行包与启动器](../distribution/README.md), [简体中文操作指南](guide/zh-CN/README.md), [第三方依赖发行完整性](GA_RELEASE_LEGAL_GATE.md).
- [JVM 负载测试证据](JVM_LOAD_EVIDENCE.md) / [带日期的 ContextForge v1.0.11 审计](CONTEXTFORGE_V1_0_11_PARITY.md).
- [MCP 历史诊断](archive/mcp-diagnostics-2026-11-21.md) — 2026-11-21 调查摘要及完整报告的检索方式。
- 工程设计：[MCP 数据面](MCP_DATA_PLANE_DESIGN_REVIEW.md)、[单次派发](LOCAL_TOOL_SINGLE_DISPATCH_DESIGN.md)、[跨 Provider 关联防护](SERVER_ASSOCIATION_PROVIDER_FENCE_DESIGN.md)、[HTTP 多协议评审](HTTP_MULTIPROTOCOL_REFERENCE_REVIEW_2026-11-21.md)。
- [MCP 与 LLM 压测报告](benchmarks/README.zh-CN.md)，含吞吐量、尾延迟、测试条件和数据来源。
- 性能：[基线与压测方法](MCP_PERFORMANCE_BASELINE_2026-11-20.md)、[2 CPU / 2 GiB 计划](MCP_2C2G_BENCHMARK_PLAN_2026-11-21.md)、[2026-11-24 测试和剖析](benchmarks/README.zh-CN.md#historical-diagnostics)。仓库不包含原始压测数据。
- 操作与范围细节：[指标](GATEWAY_METRICS.md)、[快照影子模式](snapshot-shadow.md)、[控制台验收](CONSOLE_PARITY_STATUS.md)、[外部 Bearer 方案](architecture/external-bearer-auth-profiles.md)。

## 文档维护标准

1. **以代码和工作流为准。** `pom.xml`、`CleverConfig.java`、生产代码和 `.github/workflows/` 才是检出提交的实际实现依据。功能、配置、版本或发布门禁发生变化时，**同一个 PR** 必须同步更新相应文档。
2. **不推测测试通过或 GA 状态。** 明确区分*已在源码实现*、*有测试覆盖*、*在精确 SHA 上通过*、*待合并 PR*、*已正式 GA*。静态测试通过不代表 Native 运行时已通过；未合并 PR 的功能不属于 `main`。
3. **每项事实只有一个权威位置。** 命令和配置写在 CONFIGURATION，架构写在 ARCHITECTURE，进度及证据缺口写在 CURRENT_STATE，发布门禁写在对应验收手册。其他页面只链接，不重复大段内容。
4. **避免散落带日期的进度文档。** 历史摘要放进 `docs/archive/`，历史精确快照和补丁通过 Git 历史检索。根目录不得新增 `DEV_PROGRESS_*`、`CHECKPOINT_*` 或恢复记录 Markdown。
5. **保证可审阅性。** 章节短小、引用明确的源文件/测试、使用相对 Markdown 链接，不提交凭证或环境专属秘密。优先修改权威文档，不创建第二份相互冲突的规范。
6. **同步维护 README 四语译本。** 根目录 README 和本导航各提供英文、简体中文、韩文、日文版本；英文源文修改时在同一 PR 更新翻译、语言切换链接、命令、版本、链接目标和 GA 限定。只翻译入口，不复制底层英文技术规范。

**时效性：** CURRENT_STATE 是针对其注明的源码提交进行的带日期评估，**不是实时 CI 仪表盘**。实际状态请核对精确候选 SHA 对应的工作流执行，并在基线变化后更新评估。
