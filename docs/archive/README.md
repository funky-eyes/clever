# Archived engineering evidence

These files are retained as **historical snapshots**. They are useful for provenance and debugging older feature decisions, but **must not be treated as current feature status, CI proof, production deployment instructions or GA approval**.

- [2026-08 development snapshots and recovery evidence](2026-08/README.md) — former root `DEV_PROGRESS_*`/`CURRENT_STATE_*`/`CHECKPOINT.md` and dated recovery material.
- Earlier ContextForge baseline: [v1.0.8 comparison](../CONTEXTFORGE_V1_0_8_BASELINE.md) remains at its referenced stable URL (as an explicitly dated audit). The [v1.0.11 audit](../CONTEXTFORGE_V1_0_11_PARITY.md) is also an old-SHA assessment, not an evergreen contract.

Archive policy: retain original blob bytes and filenames; use `git log --follow` and the listed source-to-archive mapping to recover original history. Dated Markdown links may point to their original checkout location. Do not silently rewrite historical claims; resolve current truth from [docs index](../README.md), [architecture review](../architecture/OVERVIEW.md), [mainline plan](../development/MAINLINE.md) and [GA ledger #72](https://github.com/funky-eyes/clever/issues/72).

New development progress belongs in a focused PR/issue with exact SHA and evidence, **not** in another root `DEV_PROGRESS_*` file.

