from pathlib import Path

readme_path = Path("README.md")
readme = readme_path.read_text()
old = "Audit retention/archival, trace events/links, richer database/Netty saturation diagnostics and full OpenTelemetry SDK parity remain follow-up work."
new = "Audit archival, trace events/links, richer database/Netty saturation diagnostics and full OpenTelemetry SDK parity remain follow-up work."
if old not in readme:
    raise SystemExit("README follow-up sentence not found")
readme_path.write_text(readme.replace(old, new, 1))

Path("DEV_PROGRESS_20260828_CURRENT.md").write_text("""# Clever 0.3.29-dev development checkpoint

## Scope

`0.3.29-dev` adds explicit, bounded retention for durable compliance audit records without changing Clever's normal append-only audit mutation model. Retention is opt-in and remains separate from future archival/export work.

## Retention policy

Retention is disabled unless `CLEVER_AUDIT_RETENTION_DAYS` is explicitly configured. The supported settings are:

```text
CLEVER_AUDIT_RETENTION_DAYS=90
CLEVER_AUDIT_RETENTION_INTERVAL_SECONDS=300
CLEVER_AUDIT_RETENTION_BATCH_SIZE=500
CLEVER_AUDIT_RETENTION_MAX_BATCHES=20
```

The retention window is bounded to 1..3650 days, the interval to 1 second..24 hours, the batch size to 1..5000 rows, and each run to 1..100 batches. The default enabled work budget is therefore at most 10,000 rows per scheduled run.

## Storage semantics

`AuditTrailStore` exposes a retention-only `deleteOlderThan(cutoffExclusive, limit)` operation. Normal audit writes remain append-only; the retention subsystem is the only built-in destructive audit path.

The JDBC implementation is portable across the supported database families:

1. select at most `limit` IDs where `timestamp < cutoff`, ordered by `timestamp,id`;
2. delete exactly those IDs in the same connection transaction while rechecking `timestamp < cutoff`;
3. commit or roll back the bounded batch.

Clever deliberately does not depend on dialect-specific `DELETE ... LIMIT`. The strict `< cutoff` contract preserves records whose timestamp is exactly equal to the retention boundary. The existing `idx_clever_audit_timestamp` index supports the bounded oldest-first selection, so no schema migration is required.

## Runtime lifecycle

`AuditRetentionService` is independent from the synchronous `AuditTrailService` write path. It starts only after the Clever server is started, runs on a single daemon platform thread using fixed-delay scheduling, and caps every run by both batch size and maximum batch count.

Cleanup failures are logged and retried at the next interval without failing request serving. Shutdown first interrupts the retention worker and waits up to five seconds for termination before the application proceeds to close server/telemetry/storage resources, preventing a retention JDBC operation from racing DataSource shutdown.

## Verification boundary

The authoritative `0.3.29-dev` lineage passes:

- Native Image metadata guard;
- deterministic dynamic-feature inventory guard;
- the complete Maven/JUnit reactor on GraalVM 25: 249 tests, 0 failures, 0 errors, 2 skipped;
- the retention settings, strict-cutoff JDBC deletion, bounded-work and active-worker shutdown tests;
- GraalVM 25 exact-reachability Native Image compilation;
- native executable generation;
- the bounded 8-second native startup/shutdown smoke gate.

## Next stage

Audit archival/export remains separate from destructive retention. Other roadmap follow-ups include trace events/links, richer database/Netty saturation diagnostics and broader OpenTelemetry parity.

## Git identity

All authoritative commits use `funky-eyes <jianbin@apache.org>`.
""")
