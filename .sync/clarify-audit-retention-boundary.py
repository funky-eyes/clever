from pathlib import Path

store_path = Path("core/src/main/java/icu/funkye/clever/audit/AuditTrailStore.java")
store = store_path.read_text()
store = store.replace(
    "     * Delete at most {@code limit} records whose timestamp is strictly older than {@code cutoffExclusive}.\n",
    "     * Retention-only destructive operation; normal audit mutation remains append-only.\n"
    "     * Delete at most {@code limit} records whose timestamp is strictly older than {@code cutoffExclusive}.\n",
    1)
store_path.write_text(store)

jdbc_path = Path("core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcAuditTrailStore.java")
jdbc = jdbc_path.read_text()
jdbc = jdbc.replace(
    "/** Append-only JDBC audit trail with bounded read/query support. */",
    "/** JDBC audit trail with append-only normal writes, bounded queries and explicit retention deletion. */",
    1)
jdbc_path.write_text(jdbc)

readme_path = Path("README.md")
readme = readme_path.read_text()
needle = "Audit retention is disabled by default and never deletes records unless an operator explicitly configures a retention window. Cleanup is bounded per run"
replacement = "Audit retention is disabled by default and never deletes records unless an operator explicitly configures a retention window. Normal audit writes remain append-only; the retention subsystem is the only built-in destructive path. Cleanup is bounded per run"
if needle not in readme:
    raise SystemExit("README retention paragraph not found")
readme_path.write_text(readme.replace(needle, replacement, 1))
