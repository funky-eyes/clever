from pathlib import Path

root = Path('.')

readme_path = root / 'README.md'
readme = readme_path.read_text()
old = '''Compliance audit records are durable in JDBC and readable through `GET /audit` and `GET /audit/{id}` behind `audit.read` (wildcard platform-admin access by default). Search supports user/action/resource/success/time filters plus bounded pagination. Management mutation audit coverage includes Gateways, Virtual Servers, Local Tools/Resources/Prompts, A2A Agents, users/roles, Teams/members, API Tokens, Roots, OAuth catalog refresh/revoke/DCR-client deletion, and configuration import/export. Audit context is recursively secret-redacted and bounded; management request bodies and one-time token values are never copied into audit context.

A read-only compliance export API is available at `GET /audit/export` behind the separate `audit.export` permission. Export is oldest-first and uses a bounded `(timestamp,id)` keyset cursor rather than offset pagination. The first request fixes a `snapshot_to` time boundary before the export request itself is audited; continuation requests must reuse the returned `to` together with `after_timestamp` and `after_id`. Continuations accept that server-returned boundary even when the next replica's wall clock is temporarily behind, while a new export still rejects a caller-supplied future `to`. Pages default to 250 records and are capped at 500. The response schema is `clever.audit.export.v1`, includes `has_more` plus a `next_cursor`, and the export action itself is written to the audit trail without copying exported record contents into its context.

Audit retention is disabled by default and never deletes records unless an operator explicitly configures a retention window. Normal audit writes remain append-only; the retention subsystem is the only built-in destructive path. Cleanup is bounded per run and uses portable select-then-delete batches rather than database-specific `DELETE ... LIMIT` syntax. Export and retention are deliberately independent in this stage: enabling retention does **not** imply archive-before-delete coordination. Deployments that require a hard archival guarantee should keep retention disabled until an external archival workflow has durably consumed the required export window. For example:

```text
CLEVER_AUDIT_RETENTION_DAYS=90
CLEVER_AUDIT_RETENTION_INTERVAL_SECONDS=300
CLEVER_AUDIT_RETENTION_BATCH_SIZE=500
CLEVER_AUDIT_RETENTION_MAX_BATCHES=20
```

The defaults above cap one scheduled run at 10,000 expired rows. Cleanup begins only after the server has started; failures are logged and retried on the next interval without affecting request serving.
'''
new = '''Compliance audit records are durable in JDBC and readable through `GET /audit` and `GET /audit/{id}`. The audit control plane is global rather than team-addressable: reads require global `audit.read`, export requires global `audit.export`, and archive acknowledgement requires global `audit.archive.ack`. A team-scoped role never satisfies these gates, and an API token with any explicit scope (`teams != null`, including a public-only empty set) is not treated as globally authorized merely because it carries the same permission string. Wildcard platform administrators and deliberately unrestricted global API tokens retain access. Search supports user/action/resource/success/time filters plus bounded pagination. Management mutation audit coverage includes Gateways, Virtual Servers, Local Tools/Resources/Prompts, A2A Agents, users/roles, Teams/members, API Tokens, Roots, OAuth catalog refresh/revoke/DCR-client deletion, and configuration import/export. Audit context is recursively secret-redacted and bounded; management request bodies and one-time token values are never copied into audit context.

A read-only compliance export API is available at `GET /audit/export`. Export is oldest-first and uses a bounded `(timestamp,id)` keyset cursor rather than offset pagination. The first request fixes a `snapshot_to` time boundary before the export request itself is audited; continuation requests must reuse the returned `to` together with `after_timestamp` and `after_id`. Continuations accept that server-returned boundary even when the next replica's wall clock is temporarily behind, while a new export still rejects a caller-supplied future `to`. Pages default to 250 records and are capped at 500. The response schema is `clever.audit.export.v1`, includes `has_more` plus a `next_cursor`, and every exported item includes a server-computed `content_sha256`. That digest is the versioned `clever.audit.record.fingerprint.v1` SHA-256 over a fixed-order, length-prefixed encoding of the immutable `AuditRecord` fields; it is deliberately independent of JSON formatting or field order.

A trusted archiver can acknowledge durable external storage with bounded `POST /audit/archive/receipts` batches of 1..500 items. Each item carries `audit_id`, the exported `content_sha256`, and an optional opaque `archive_ref`. Clever batch-reads the source records and verifies every submitted fingerprint before any receipt is written. The JDBC write is atomic for the validated batch, same `(destination,audit_id,content_sha256,archive_ref)` retries are idempotent, and conflicting immutable metadata is rejected rather than overwritten. The fingerprint proves which Clever audit record was acknowledged; it is not by itself proof that an external object store is durable, so the `audit.archive.ack` credential remains part of the trust boundary.

Archive receipts live in the independent `clever_audit_archive_receipt` sidecar and intentionally have no foreign key to `clever_audit_trail`. Normal audit rows remain append-only, while receipts survive later deletion of the source audit row as durable evidence of the acknowledged destination, fingerprint, archive reference and acknowledgement time.

Audit retention is disabled by default and never deletes records unless an operator explicitly configures a retention window. Cleanup is bounded per run and uses portable select-then-delete batches rather than database-specific `DELETE ... LIMIT` syntax. Operators that require archive-before-delete semantics can additionally set `CLEVER_AUDIT_RETENTION_REQUIRED_ARCHIVE_DESTINATION`; in that mode each retention batch selects only expired audit rows that have a durable receipt for exactly that destination. Receipts for another destination never authorize deletion, records exactly at the cutoff remain, and receipt rows themselves are preserved. Leaving the required destination unset retains the earlier bounded retention behavior. For example:

```text
CLEVER_AUDIT_RETENTION_DAYS=90
CLEVER_AUDIT_RETENTION_INTERVAL_SECONDS=300
CLEVER_AUDIT_RETENTION_BATCH_SIZE=500
CLEVER_AUDIT_RETENTION_MAX_BATCHES=20
CLEVER_AUDIT_RETENTION_REQUIRED_ARCHIVE_DESTINATION=compliance-primary
```

The defaults above cap one scheduled run at 10,000 expired rows. Cleanup begins only after the server has started; failures are logged and retried on the next interval without affecting request serving. No timestamp-only archive watermark is used, so multi-replica clock skew or a late-arriving record with an older timestamp cannot be mistaken for per-record archive acknowledgement.
'''
if readme.count(old) != 1:
    raise SystemExit(f'README audit section anchor count={readme.count(old)}')
readme_path.write_text(readme.replace(old, new, 1))

progress = '''# Clever 0.3.31-dev development checkpoint

## Scope

`0.3.31-dev` closes the archive-before-delete gap left intentionally open in `0.3.30-dev`. It adds durable per-record archive receipts, server-verified record fingerprints, a bounded acknowledgement API, an opt-in receipt-gated retention policy, and global-only authorization for the compliance-audit control plane.

## Durable archive receipt model

JDBC migration v5 creates `clever_audit_archive_receipt` keyed by `(destination,audit_id)` with immutable `content_sha256`, optional opaque `archive_ref`, and `archived_at`. The sidecar intentionally has no foreign key to `clever_audit_trail`: the acknowledgement API validates the live source record before insertion, while the receipt must survive later retention of that source row so the archive evidence is not destroyed together with the data it authorized for deletion.

Receipt writes are bounded to 1..500 items, transactional, and race-safe. The JDBC implementation uses a savepoint around each primary-key insert so PostgreSQL-style transaction poisoning from a concurrent unique-key winner can be recovered without abandoning the surrounding batch. Same immutable receipt metadata is idempotent and counted as already present; a different fingerprint or archive reference for an existing `(destination,audit_id)` is a conflict and is never overwritten.

## Stable record fingerprint

`AuditRecordFingerprint` defines `clever.audit.record.fingerprint.v1`, a SHA-256 over a fixed-order, length-prefixed encoding of every immutable `AuditRecord` field. Null and empty remain distinct, longs use fixed-width big-endian encoding, and booleans use one byte. The digest therefore does not depend on Jackson field ordering or whitespace.

`GET /audit/export` includes that digest as additive `content_sha256` metadata on each exported item.

## Archive acknowledgement API

`POST /audit/archive/receipts` requires global `audit.archive.ack` and accepts one destination plus 1..500 receipt items. Each item includes `audit_id`, `content_sha256`, and optional `archive_ref`.

Before writing anything, Clever rejects duplicate IDs, batch-reads every referenced source record, rejects missing rows, and recomputes every submitted fingerprint. Only a fully validated batch reaches the atomic receipt-store operation. The response reports newly acknowledged versus already-present receipt counts. The acknowledgement operation itself is audited without copying fingerprints or archive references into audit context.

The fingerprint binds an acknowledgement to the exact Clever audit record; it does not independently attest external storage durability. Trust in the archiver is represented by possession of the global acknowledgement permission.

## Global audit authorization

Compliance audit is not team-addressable. `GET /audit`, `GET /audit/{id}`, `GET /audit/export`, and `POST /audit/archive/receipts` now use a global-only permission gate.

Team-role permissions do not satisfy this gate. API-token permissions are flattened in the existing token model, so any token with `teams != null` is explicitly rejected by `hasGlobalPermission`, including public-only tokens with an empty team set. Unrestricted tokens (`teams == null`), bootstrap credentials, and session/OIDC identities that actually hold a global permission remain valid.

## Receipt-gated retention

`CLEVER_AUDIT_RETENTION_REQUIRED_ARCHIVE_DESTINATION` is optional. When unset, `0.3.29` bounded retention semantics remain unchanged. When set together with enabled retention, every delete batch is restricted to rows where:

```text
timestamp < cutoff
AND EXISTS receipt(destination = configured_destination, audit_id = row.id)
```

Selection and deletion stay bounded and oldest-first. A receipt for another destination cannot authorize deletion, a row exactly at the cutoff remains, and the receipt survives source-row deletion. Clever deliberately does not use an `archived_through_timestamp` watermark, avoiding unsafe assumptions under replica clock skew and late-arriving old timestamps.

## Verification boundary

The authoritative `0.3.31-dev` product lineage passes:

- Native Image metadata guard;
- deterministic dynamic-feature inventory guard;
- the complete Maven/JUnit reactor on GraalVM 25: 266 tests, 0 failures, 0 errors, 2 skipped;
- H2 PostgreSQL/MySQL compatibility migration-v5 checks, including the absence of a source-row foreign key;
- receipt idempotency/conflict and concurrent-primary-key recovery contracts;
- destination-specific bounded deletion and strict cutoff behavior;
- receipt-survives-source-retention regression coverage;
- fingerprint golden-value/mutation tests and bounded batch acknowledgement validation;
- global-vs-team/session/scoped-token authorization tests;
- GraalVM 25 exact-reachability Native Image compilation;
- native executable generation;
- the bounded 8-second native startup/shutdown smoke gate.

## Next stage

Audit archive/retention now has an explicit per-record safety contract. The next roadmap slice can move to trace events/links and broader OpenTelemetry parity, followed by richer JDBC/Netty saturation diagnostics. A later audit operations slice may add receipt inventory/aging policy if long-term receipt lifecycle management becomes necessary; it must not weaken the archive-before-delete evidence contract by default.

## Git identity

All authoritative commits use `funky-eyes <jianbin@apache.org>`.
'''
(root / 'DEV_PROGRESS_20260828_CURRENT.md').write_text(progress)
