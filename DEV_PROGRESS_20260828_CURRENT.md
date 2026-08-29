# Clever 0.3.31-dev development checkpoint

## Scope

`0.3.31-dev` closes the archive-before-delete gap left intentionally open in `0.3.30-dev`. It adds durable per-record archive receipts, server-verified record fingerprints, a bounded acknowledgement API, an opt-in receipt-gated retention policy, and global-only authorization for the compliance-audit control plane.

## Durable archive receipt model

JDBC migration v5 creates `clever_audit_archive_receipt` keyed by `(destination,audit_id)` with immutable `content_sha256`, optional opaque `archive_ref`, `archived_at`, and required `acknowledged_by` provenance. The sidecar intentionally has no foreign key to `clever_audit_trail`: the acknowledgement API validates the live source record before insertion, while the receipt must survive later retention of that source row so the archive evidence is not destroyed together with the data it authorized for deletion.

Receipt writes are bounded to 1..500 items, transactional, and race-safe. The JDBC implementation uses a savepoint around each primary-key insert so PostgreSQL-style transaction poisoning from a concurrent unique-key winner can be recovered without abandoning the surrounding batch. Same immutable receipt metadata is idempotent and counted as already present; a different fingerprint or archive reference for an existing `(destination,audit_id)` is a conflict and is never overwritten. The first `acknowledged_by` and acknowledgement time remain authoritative when another trusted archiver retries the same receipt.

## Stable record fingerprint

`AuditRecordFingerprint` defines `clever.audit.record.fingerprint.v1`, a SHA-256 over a fixed-order, length-prefixed encoding of every immutable `AuditRecord` field. Null and empty remain distinct, longs use fixed-width big-endian encoding, and booleans use one byte. The digest therefore does not depend on Jackson field ordering or whitespace.

`GET /audit/export` includes that digest as additive `content_sha256` metadata on each exported item.

## Archive acknowledgement API

`POST /audit/archive/receipts` requires global `audit.archive.ack` and accepts one destination plus 1..500 receipt items. Each item includes `audit_id`, `content_sha256`, and optional `archive_ref`.

Before writing anything, Clever rejects duplicate IDs, batch-reads every referenced source record, rejects missing rows, and recomputes every submitted fingerprint. Only a fully validated batch reaches the atomic receipt-store operation. Every newly persisted receipt records the authenticated global principal subject as `acknowledged_by`; the response reports newly acknowledged versus already-present receipt counts. The acknowledgement operation itself is audited without copying fingerprints or archive references into audit context.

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
- receipt-survives-source-retention regression coverage, including durable first-acknowledger provenance;
- fingerprint golden-value/mutation tests and bounded batch acknowledgement validation;
- global-vs-team/session/scoped-token authorization tests;
- GraalVM 25 exact-reachability Native Image compilation;
- native executable generation;
- the bounded 8-second native startup/shutdown smoke gate.

## Next stage

Audit archive/retention now has an explicit per-record safety contract. The next roadmap slice can move to trace events/links and broader OpenTelemetry parity, followed by richer JDBC/Netty saturation diagnostics. A later audit operations slice may add receipt inventory/aging policy if long-term receipt lifecycle management becomes necessary; it must not weaken the archive-before-delete evidence contract by default.

## Git identity

All authoritative commits use `funky-eyes <jianbin@apache.org>`.
