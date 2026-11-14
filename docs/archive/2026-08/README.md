# August 2026 archive — 0.2 / 0.3 development lineage

This folder consolidates the checkpoint and recovery notes that previously appeared at the repository root, in `checkpoint-notes/` and in `recovery-notes/`, plus the former `docs/DEV_CHECKPOINT_20260830_0334.md`.

**Preservation:** all moved records use their **exact original Git blob SHA**, including the tracked-diff `.patch` files. Moves do not imply that an old claim remains correct on today's source. Some old relative Markdown links and shell paths assume their original layout and are intentionally not edited.

## What is here

- `DEV_PROGRESS_20260826*`, `DEV_PROGRESS_20260827*`, `DEV_PROGRESS_20260828*` — incremental dated feature milestones; `CURRENT` in a filename meant **current in August**, not current now.
- `CURRENT_STATE_20260827.md`, `CHECKPOINT.md`, `RECOVERY_NOTE.md` and `SESSION_DELTA_NOT_MATERIALIZED.md` — old source/recovery boundaries.
- `DEV_CHECKPOINT_20260830_0334.md` — historical 0.3.34 gRPC/AppBridge checkpoint, previously stored in `docs/`.
- [checkpoint-notes](checkpoint-notes/) — old status/inventory and tracked diffs.
- [recovery-notes](recovery-notes/) — old source restoration status, inventories and diffs.

## How to interpret

Do not infer implemented/unfinished GA features by comparing these old files in filename order. The supported JVM GA scope and evidence are maintained in [current mainline](../../development/MAINLINE.md) and [issue #72](https://github.com/funky-eyes/clever/issues/72). Before reusing an old technique or command, inspect the version-specific file from the original Git commit and retest on an exact new SHA.

