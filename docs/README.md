# Clever documentation

**Languages:** [English](README.md) | [简体中文](README.zh-CN.md) | [한국어](README.ko-KR.md) | [日本語](README.ja-JP.md)

**Project overview:** [README](../README.md).

**Licensing:** [Apache-2.0 AND Anti-996 policy](LICENSE_POLICY.md) — both terms apply to Clever-owned work; see [LICENSE](../LICENSE).

This is the **single navigation entry point** for active project documentation. The repository root keeps `README.md`, its `README.<locale>.md` translations and `AGENTS.md` as maintained Markdown entry points. Old daily development notes, recovered-worktree inventories and patch dumps are summarized in [the historical archive](archive/development-history.md), not treated as current specifications.

## Read in this order

| Need | Authoritative document |
| --- | --- |
| Historical source assessment (2026-11-15) and verification boundaries | [CURRENT_STATE.md](CURRENT_STATE.md) |
| Component and protocol architecture | [ARCHITECTURE.md](ARCHITECTURE.md) |
| Production configuration and examples | [CONFIGURATION.md](CONFIGURATION.md) |
| OAuth, OIDC, outbound network trust | [OAUTH_SECURITY.md](OAUTH_SECURITY.md) |
| Database backends and durable Task state | [STORAGE.md](STORAGE.md) |
| Delegated Workload identity and audit | [WORKLOAD_IDENTITY_PROPAGATION.md](WORKLOAD_IDENTITY_PROPAGATION.md) |
| Metrics, tracing, audit retention | [OPERATIONS.md](OPERATIONS.md) |
| Notification-outbox performance decision gate | [NOTIFICATION_OUTBOX_PERFORMANCE.md](NOTIFICATION_OUTBOX_PERFORMANCE.md) |
| ContextForge comparison, not parity certification | [COMPATIBILITY.md](COMPATIBILITY.md) |
| AISIX OSS LLM migration checks and evidence | [Source-linked comparison](llm-aisix-matrix/README.md) |
| Native Image engineering invariants | [NATIVE_IMAGE.md](NATIVE_IMAGE.md) |

## Release and validation

- [JVM GA runbook](jvm-ga.md) — GraalVM 25 shaded JAR, independent exact-candidate evidence.
- [Native Image GA runbook](release-candidate.md) — separate, strict Native binary and QUIC/HTTP/3 runtime gate.
- [Historical development timeline](archive/development-history.md) — archived decisions and source-recovery context, **not a current QA report**.
- [Agent/contributor rules](../AGENTS.md) — kept at the root because project agents consume it there.

## Additional integration guides

- [Architecture overview and review](architecture/OVERVIEW.md) and [JVM-first mainline plan](development/MAINLINE.md).
- [Distribution and launcher](../distribution/README.md), [five-language operator guides](guide/README.md), and [third-party release integrity](GA_RELEASE_LEGAL_GATE.md).
- [JVM load evidence](JVM_LOAD_EVIDENCE.md) and [dated ContextForge v1.0.11 audit](CONTEXTFORGE_V1_0_11_PARITY.md).
- [Historical MCP diagnostics](archive/mcp-diagnostics-2026-11-21.md) — consolidated 2026-11-21 investigations and links to full reports.
- Engineering decisions: [MCP data plane](MCP_DATA_PLANE_DESIGN_REVIEW.md), [single-dispatch transport](LOCAL_TOOL_SINGLE_DISPATCH_DESIGN.md), [cross-provider association fence](SERVER_ASSOCIATION_PROVIDER_FENCE_DESIGN.md), and [HTTP multiprotocol review](HTTP_MULTIPROTOCOL_REFERENCE_REVIEW_2026-11-21.md).
- [MCP and LLM benchmark report](benchmarks/README.md) with throughput, tail latency, test conditions and data sources.
- Performance: [benchmark baseline and procedure](MCP_PERFORMANCE_BASELINE_2026-11-20.md), [2 CPU / 2 GiB plan](MCP_2C2G_BENCHMARK_PLAN_2026-11-21.md), and [2026-11-24 results and profiling](benchmarks/README.md#historical-diagnostics). Raw benchmark captures are not included in the repository.
- Detailed operation and scope: [metrics](GATEWAY_METRICS.md), [snapshot shadow mode](snapshot-shadow.md), [console acceptance](CONSOLE_PARITY_STATUS.md), and [external bearer profile proposal](architecture/external-bearer-auth-profiles.md).

## Documentation maintenance standard

1. **Code and workflows win.** `pom.xml`, `CleverConfig.java`, production code and `.github/workflows/` define what the checked-out commit actually implements. Correct the relevant document in the **same PR** when behavior, config, version or a release gate changes.
2. **No speculative green status.** Label claims precisely as *implemented in source*, *covered by a test*, *passed on exact SHA*, *pending PR* or *GA promoted*. A passed static check does not prove a Native runtime; a feature on an unmerged PR is not in `main`.
3. **One owner per fact.** Keep commands/config in CONFIGURATION, architecture in ARCHITECTURE, progress and evidence gaps in CURRENT_STATE, release gates in the corresponding runbooks. Link instead of copying paragraphs.
4. **No dated progress-note sprawl.** Put historical summaries under `docs/archive/` and rely on Git history for old exact snapshots/patches. No new `DEV_PROGRESS_*`, `CHECKPOINT_*` or recovery Markdown at the root.
5. **Keep docs reviewable.** Short sections, named source/test references, relative Markdown links, no credentials or environment-specific secrets. Prefer correcting the canonical page over adding a second conflicting page.
6. **Keep README translations synchronized.** Maintain root `README.md` and `docs/README.md` navigation in English, Simplified Chinese, Korean and Japanese in the same PR. Preserve commands, version numbers, link targets and GA qualification. Translate the entry points, but link to the canonical English technical specifications instead of duplicating them.

**Freshness:** CURRENT_STATE is an explicitly dated assessment of its cited source commit; it is not a live CI dashboard. For actual status, inspect the relevant workflow run on the exact candidate SHA and update the assessment when the baseline changes.
