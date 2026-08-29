from pathlib import Path

root = Path('.')

readme_path = root / 'README.md'
readme = readme_path.read_text()
anchor = '''Compliance audit records are durable in JDBC and readable through `GET /audit` and `GET /audit/{id}` behind `audit.read` (wildcard platform-admin access by default). Search supports user/action/resource/success/time filters plus bounded pagination. Management mutation audit coverage includes Gateways, Virtual Servers, Local Tools/Resources/Prompts, A2A Agents, users/roles, Teams/members, API Tokens, Roots, OAuth catalog refresh/revoke/DCR-client deletion, and configuration import/export. Audit context is recursively secret-redacted and bounded; management request bodies and one-time token values are never copied into audit context.

Audit retention is disabled by default and never deletes records unless an operator explicitly configures a retention window. Normal audit writes remain append-only; the retention subsystem is the only built-in destructive path. Cleanup is bounded per run and uses portable select-then-delete batches rather than database-specific `DELETE ... LIMIT` syntax. For example:
'''
replacement = '''Compliance audit records are durable in JDBC and readable through `GET /audit` and `GET /audit/{id}` behind `audit.read` (wildcard platform-admin access by default). Search supports user/action/resource/success/time filters plus bounded pagination. Management mutation audit coverage includes Gateways, Virtual Servers, Local Tools/Resources/Prompts, A2A Agents, users/roles, Teams/members, API Tokens, Roots, OAuth catalog refresh/revoke/DCR-client deletion, and configuration import/export. Audit context is recursively secret-redacted and bounded; management request bodies and one-time token values are never copied into audit context.

A read-only compliance export API is available at `GET /audit/export` behind the separate `audit.export` permission. Export is oldest-first and uses a stable `(timestamp,id)` keyset cursor rather than offset pagination. The first request fixes a `snapshot_to` boundary before the export request itself is audited; continuation requests reuse that boundary with `after_timestamp` and `after_id`. Pages default to 250 records and are capped at 500. The response schema is `clever.audit.export.v1`, includes `has_more` plus a `next_cursor`, and the export action itself is written to the audit trail without copying exported record contents into its context.

Audit retention is disabled by default and never deletes records unless an operator explicitly configures a retention window. Normal audit writes remain append-only; the retention subsystem is the only built-in destructive path. Cleanup is bounded per run and uses portable select-then-delete batches rather than database-specific `DELETE ... LIMIT` syntax. Export and retention are deliberately independent in this stage: enabling retention does **not** imply archive-before-delete coordination. Deployments that require a hard archival guarantee should keep retention disabled until an external archival workflow has durably consumed the required export snapshot. For example:
'''
if readme.count(anchor) != 1:
    raise SystemExit('README audit anchor mismatch')
readme_path.write_text(readme.replace(anchor, replacement, 1))

progress = '''# Clever 0.3.30-dev development checkpoint

## Scope

`0.3.30-dev` adds a bounded, resumable compliance-audit export surface on top of the durable JDBC audit store. The export path is read-only and remains deliberately separate from the destructive retention subsystem introduced in `0.3.29-dev`.

## Export contract

`GET /audit/export` requires the dedicated `audit.export` permission. It supports the existing user/action/resource/success filters plus an optional `from` bound, and returns `clever.audit.export.v1` pages in deterministic `timestamp ASC, id ASC` order.

The first page fixes a `snapshot_to` boundary before the export request's own audit record can be created. Continuation uses the returned `after_timestamp` + `after_id` keyset while reusing the same `to` value. This avoids offset drift when new audit records are appended while an export is in progress.

Pages default to 250 records and are capped at 500. A page returns `has_more` and, when needed, `next_cursor` containing `to`, `after_timestamp` and `after_id`. Cursor components are validated as a pair and against the export time range.

## Storage semantics

`AuditTrailStore` now exposes a read-only `exportPage(AuditExportQuery)` capability. The JDBC implementation applies the requested filters and snapshot bound, then advances with:

```text
(timestamp > after_timestamp)
OR (timestamp = after_timestamp AND id > after_id)
```

It requests at most `limit + 1` rows, returns at most `limit`, and uses the extra row only to determine `has_more`. No export operation mutates audit state or invokes retention.

## Security and auditability

Export is intentionally separated from ordinary `audit.read`. Wildcard platform administrators retain access, while narrower roles must be granted `audit.export` explicitly. Every successful export page is itself recorded as `AuditAction.EXPORT` with only bounded operational context (`from`, `snapshot_to`, `limit`, result count and `has_more`); exported audit payloads are not copied into that context. Store failures are audited with a generic failure message rather than raw database details.

The exact `/audit/export` route is registered before `/audit/{id}` so `export` cannot be interpreted as an audit-record identifier.

## Retention interaction

`0.3.30-dev` does not claim an atomic archive-before-delete protocol. Concurrent retention can delete an older record before a later export page reaches it. Deployments that require guaranteed archival before deletion should leave retention disabled until a durable external archive workflow has consumed the required snapshot. Coordinating durable archival checkpoints with retention is a follow-up stage rather than coupling external I/O to the request-time export endpoint.

## Verification boundary

The authoritative `0.3.30-dev` lineage passes:

- Native Image metadata guard;
- deterministic dynamic-feature inventory guard;
- the complete Maven/JUnit reactor on GraalVM 25: 257 tests, 0 failures, 0 errors, 2 skipped;
- API contract tests for snapshot isolation, keyset continuation, current-request exclusion and exact route precedence;
- JDBC tests for stable oldest-first pagination, same-timestamp ID continuation and filter preservation;
- GraalVM 25 exact-reachability Native Image compilation;
- native executable generation;
- the bounded 8-second native startup/shutdown smoke gate.

## Next stage

The next audit stage should add a durable archival checkpoint/sink contract that can explicitly gate retention when archive-before-delete semantics are required. Other roadmap follow-ups remain trace events/links, richer database/Netty saturation diagnostics and broader OpenTelemetry parity.

## Git identity

All authoritative commits use `funky-eyes <jianbin@apache.org>`.
'''
(root / 'DEV_PROGRESS_20260828_CURRENT.md').write_text(progress)
