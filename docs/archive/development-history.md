# Archived development history (2026-08)

**Historical summary only.** This replaces the many 2026-08-26/28 `DEV_PROGRESS_*`, `CURRENT_STATE_20260827.md`, `CHECKPOINT.md`, `RECOVERY_NOTE.md`, `SESSION_DELTA_NOT_MATERIALIZED.md`, `docs/DEV_CHECKPOINT_20260830_0334.md` and the `checkpoint-notes/` and `recovery-notes/` worktree dumps previously committed at the root. The original file bytes and large patch artifacts remain retrievable in Git history, rather than cluttering the active documentation.

## Milestones, not current claims

| Date / development checkpoints | Historical subject |
| --- | --- |
| 2026-08-26 — 0.2 → 0.3.5 | Recovered source after interrupted worktrees; deliberately separated *materialized code* from session-only intentions. MCP Tasks, `subscriptions/listen`, registry refresh, Virtual Server scoping, import/export and SSRF policies evolved through early checkpoints. |
| 2026-08-27 — 0.3.9 → 0.3.10 | JDBC provider abstraction, MySQL dialect, local catalog/REST Tools, A2A foundations and portable configuration work. |
| 2026-08-27 — 0.3.11 → 0.3.17 | Gateway OAuth client credentials, per-user PKCE, RFC 8414 discovery, DCR/CIMD, issuer and authorization-response constraints. |
| 2026-08-28 — 0.3.18 → 0.3.20 | RFC 9728 protected-resource metadata, issuer-bound tokens and RFC 8693 exchange, local and JDBC cache/lease fences. |
| 2026-08-28 — 0.3.21 → 0.3.24 | Prometheus metrics, JDBC audit hardening, W3C tracing/OTLP, JDBC/Hikari and Netty operational metrics. |
| 2026-08-28 — 0.3.25 → 0.3.27 | Native reachability contract, OpenAPI-to-REST Tool execution and bounded output-schema enforcement. |
| 2026-08-28/30 — 0.3.33 → 0.3.34 | gRPC registry and unary Tool projection; initial MCP Apps/AppBridge session and extension work. The historical checkpoint had a narrowly scoped test record, not current GA certification. |
| Later `0.3.41` line | Release-candidate, UI and runtime acceptance work; [current source state](../CURRENT_STATE.md) supersedes the August snapshot. |

## Source-recovery caveat

Several August checkpoints explicitly stated that the live worktree disappeared, or that code described in a session was **not materialized** in the recoverable archive. Their validation counts and open blockers apply only to that named checkpoint. The old `0.3.26` note mentioned Java 21 source compatibility, which was subsequently superseded by the checked-in **Java 25** policy. Never use these notes as a current version, implementation, CI or release-readiness assertion.

## Exact archival retrieval

The pre-cleanup `main` commit was `c0760b5c05993bbd44355d15ff6cfac60a746b94`. Git retains the exact historical Markdown, inventory files and 139/174 KB patch artifacts without copying them into `docs/`:

```bash
git show c0760b5c05993bbd44355d15ff6cfac60a746b94:DEV_PROGRESS_20260828_0.3.27.md
git show c0760b5c05993bbd44355d15ff6cfac60a746b94:docs/DEV_CHECKPOINT_20260830_0334.md
git show c0760b5c05993bbd44355d15ff6cfac60a746b94:checkpoint-notes/WORKTREE_TRACKED_DIFF_0.3.1.patch
git show c0760b5c05993bbd44355d15ff6cfac60a746b94:recovery-notes/WORKTREE_TRACKED_DIFF_20260826.patch
```

For other old filenames: `git ls-tree -r --name-only c0760b5c05993bbd44355d15ff6cfac60a746b94` and `git show <sha>:<path>`. This archive is deliberately **small and losslessly traceable through Git**, not a replacement for the current code or runbooks.
