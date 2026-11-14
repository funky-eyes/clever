# Clever documentation hub

**Start here for current engineering and design.** This index distinguishes maintained contracts from historical checkpoints. It does not supersede the GitHub GA acceptance ledger or claim a GA release.

## Read in this order

1. [Architecture overview and bounded review](architecture/OVERVIEW.md) — the runtime, boundaries, strong points, and evidence-based design risks.
2. [JVM-first mainline development plan](development/MAINLINE.md) — what blocks the product milestone, what can wait, and the PR acceptance rule.
3. [Repository README](../README.md) — installation, protocols, commands and runtime configuration.
4. [Developer guardrails](../AGENTS.md) — detailed compatibility, security and GraalVM instructions; intentionally retained in repository root for coding agents.
5. [Historical archive](archive/README.md) — dated progress snapshots, old recovery notes, and checkpoint evidence; **not** the current roadmap.

The **current acceptance state** belongs in [JVM GA issue #72](https://github.com/funky-eyes/clever/issues/72), with [legal approval #85](https://github.com/funky-eyes/clever/issues/85) and [multi-replica/soak #86](https://github.com/funky-eyes/clever/issues/86). [Draft integration PR #54](https://github.com/funky-eyes/clever/pull/54) is the code workstream. Issue/PR status changes; dated documents should never be treated as live CI status.

## Maintained technical contracts

| Area | Maintained source | Use |
| --- | --- | --- |
| Runtime components and decisions | [Architecture overview](architecture/OVERVIEW.md) | End-to-end boundaries, scoped risks and deliberate non-goals |
| JDBC storage and migrations | [STORAGE.md](STORAGE.md) | MySQL/PostgreSQL/H2, backend SPI and SQL durability |
| Identity/workload enforcement | [WORKLOAD_IDENTITY_PROPAGATION.md](WORKLOAD_IDENTITY_PROPAGATION.md) | Delegated permission intersection, MCP authorization and audit |
| Notification/Task Outbox evidence | [NOTIFICATION_OUTBOX_PERFORMANCE.md](NOTIFICATION_OUTBOX_PERFORMANCE.md) | **Do not optimize** the publication fence without measured symptoms |
| ContextForge non-protocol comparison | [CONTEXTFORGE_V1_0_11_PARITY.md](CONTEXTFORGE_V1_0_11_PARITY.md) | **Dated audit**, not proof of current implementation or a blanket GA feature promise |
| Previous comparison baseline | [CONTEXTFORGE_V1_0_8_BASELINE.md](CONTEXTFORGE_V1_0_8_BASELINE.md) | Historical comparison referenced by v1.0.11 audit |

## Development and validation

- [JVM-first mainline](development/MAINLINE.md) — deliverable, P0/P1/P2 and completion gates.
- [JVM load evidence helper](JVM_LOAD_EVIDENCE.md) — bounded local `/health` instrumentation, **not** representative MCP soak.
- [Native Image engineering contract](NATIVE_IMAGE.md) — compatibility guardrails; real Native build is a later milestone.

## Release and operations

- [JVM GA runbook](jvm-ga.md) — canonical SHA, exact JVM RC, SHA-256 and promotion.
- [Native release-candidate runbook](release-candidate.md) — **deferred** Native Image release path.
- [Legal/third-party release gate](GA_RELEASE_LEGAL_GATE.md) — reviewer-approved LICENSE/NOTICE, packed copies and source digests.
- [Distribution layout and launcher](../distribution/README.md) — kept next to packaging implementation.
- [Five-language operator guides](guide/README.md) — kept together because the distributions embed these stable paths.

## Directory policy (effective from this review)

- `docs/` is the **single documentation index**. New active design docs go in `docs/architecture/` and new work plans in `docs/development/`. Keep existing referenced technical/runbook paths stable unless migration has a clear benefit and all links are updated.
- Version/date-specific engineering checkpoints and recovery artifacts go under `docs/archive/<period>/`. Do not create more `DEV_PROGRESS_*` files in the repository root. Use Git history, issue/PR conversations and a concise current plan instead.
- `README.md` and `AGENTS.md` remain at root for onboarding and tool discovery; `distribution/README.md` stays by its implementation. This is deliberate, not uncontrolled scattering.
- Historical material is retained **byte-for-byte**, not silently rewritten to fit present assumptions. Its old relative links are references to the original checkout; use the archive inventory and Git history for recovery.
- A docs-only change still alters the Git tree: it must not be retroactively attached to an already-frozen exact-SHA JVM RC.

