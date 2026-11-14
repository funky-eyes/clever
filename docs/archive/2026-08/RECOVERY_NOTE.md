# Clever recovery checkpoint 0.3 - 2026-08-26

This bundle is intentionally conservative.

## Recoverable source baseline

The complete source tree in this bundle is the exact source recovered from:

- `clever-checkpoint-20260826-0.2.zip`

It contains 97 files and is the latest complete source tree physically available in the current runtime.

## Important recovery boundary

During the conversation after checkpoint 0.2, additional implementation work was discussed and reported for Tasks, subscriptions, Virtual Servers, cache scoping and further ContextForge wire compatibility. However, those post-0.2 source edits are not present in the currently accessible filesystem.

Therefore this recovery bundle DOES NOT claim those changes are present in Java source. They are recorded in `SESSION_DELTA_NOT_MATERIALIZED.md` so the work can be reconstructed without silently pretending the source contains it.

This is preferable to shipping an archive falsely labelled as a fully materialized 0.3 source checkpoint.
