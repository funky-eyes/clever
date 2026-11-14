# August 2026 archive — 0.2 / 0.3 development lineage

This folder consolidates the checkpoint and recovery notes that previously appeared at the repository root, in `checkpoint-notes/` and in `recovery-notes/`, plus the former `docs/DEV_CHECKPOINT_20260830_0334.md`.

**Preservation:** all moved records use their **exact original Git blob SHA**, including the tracked-diff `.patch` files. Moves do not imply that an old claim remains correct on today's source. Some old relative Markdown links and shell paths assume their original layout and are intentionally not edited.

## Old-to-new locations (all 42 files)

| Old location | New location | Count |
| --- | --- | ---: |
| Root: `DEV_PROGRESS_*`, `CURRENT_STATE_*`, `CHECKPOINT.md`, `RECOVERY_NOTE.md`, `SESSION_DELTA_NOT_MATERIALIZED.md` | This folder, with the **same filenames** | 27 |
| `docs/DEV_CHECKPOINT_20260830_0334.md` | `DEV_CHECKPOINT_20260830_0334.md` here | 1 |
| `checkpoint-notes/*` | [checkpoint-notes/](checkpoint-notes/) | 7 |
| `recovery-notes/*` | [recovery-notes/](recovery-notes/) | 7 |

The `DEV_PROGRESS_20260826*`–`DEV_PROGRESS_20260828*` series captures incremental feature milestones; `CURRENT` meant *current in August 2026*, not current today. The former `docs/DEV_CHECKPOINT_20260830_0334.md` describes a historical gRPC/AppBridge checkpoint, not a current feature backlog. The other files contain historical Git status, restore evidence and original patches.

## How to interpret

Do not infer implemented/unfinished GA features by comparing these old files in filename order. The supported JVM GA scope and evidence are maintained in [current mainline](../../development/MAINLINE.md) and [issue #72](https://github.com/funky-eyes/clever/issues/72). Before reusing an old technique or command, inspect the version-specific file from the original Git commit and retest on an exact new SHA.

