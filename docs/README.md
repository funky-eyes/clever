# Clever documentation

**Languages:** [English](README.md) | [简体中文](README.zh-CN.md) | [한국어](README.ko-KR.md) | [日本語](README.ja-JP.md)

**Project overview:** [README](../README.md).

**Licensing:** [Apache-2.0 AND Anti-996 policy](LICENSE_POLICY.md) — both terms apply to Clever-owned work; see [LICENSE](../LICENSE).

## Read in this order

| Need | Authoritative document |
| --- | --- |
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
- [Agent/contributor rules](../AGENTS.md) — kept at the root because project agents consume it there.

## Additional integration guides

- [JVM-first mainline plan](development/MAINLINE.md)
- [Distribution and launcher](../distribution/README.md), [five-language operator guides](guide/README.md), and [third-party release integrity](GA_RELEASE_LEGAL_GATE.md).
- [JVM load evidence](JVM_LOAD_EVIDENCE.md)
- [MCP data plane](MCP_DATA_PLANE_DESIGN_REVIEW.md) and [cross-provider association design](SERVER_ASSOCIATION_PROVIDER_FENCE_DESIGN.md)
- [MCP and LLM benchmark report](benchmarks/README.md) and [benchmark instructions](../benchmark/README.md)
- Detailed operation and scope: [metrics](GATEWAY_METRICS.md), [snapshot shadow mode](snapshot-shadow.md), [console acceptance](CONSOLE_PARITY_STATUS.md), and [external bearer profile proposal](architecture/external-bearer-auth-profiles.md).

## Documentation maintenance standard

1. **Code and workflows win.** `pom.xml`, `CleverConfig.java`, production code and `.github/workflows/` define what the checked-out commit actually implements. Correct the relevant document in the **same PR** when behavior, config, version or a release gate changes.
2. **No speculative green status.** Label claims precisely as *implemented in source*, *covered by a test*, *passed on exact SHA*, *pending PR* or *GA promoted*. A passed static check does not prove a Native runtime; a feature on an unmerged PR is not in `main`.
3. **Keep each fact in one place.** Use CONFIGURATION for commands and settings, ARCHITECTURE for system design and the release runbooks for acceptance criteria. Link to the source of each fact.
4. **Use Git history for earlier revisions.** Keep daily progress reports, patches and worktree recovery notes out of the documentation.
5. **Keep docs reviewable.** Short sections, named source/test references, relative Markdown links, no credentials or environment-specific secrets. Prefer correcting the canonical page over adding a second conflicting page.
6. **Keep README translations synchronized.** Maintain root `README.md` and `docs/README.md` navigation in English, Simplified Chinese, Korean and Japanese in the same PR. Preserve commands, version numbers, link targets and GA qualification. Translate the entry points, but link to the canonical English technical specifications instead of duplicating them.

**Verification.** Check the workflow run for the exact candidate commit before reporting results.
