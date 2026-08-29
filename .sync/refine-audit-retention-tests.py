from pathlib import Path

path = Path("core/src/test/java/icu/funkye/clever/persistence/JdbcAuditTrailStoreTest.java")
text = path.read_text()
old = '''        store.append(record("r1", 100, AuditAction.CREATE, "gateway", "g1", "u1", true));
        store.append(record("r2", 200, AuditAction.CREATE, "gateway", "g2", "u1", true));
        store.append(record("r3", 300, AuditAction.CREATE, "gateway", "g3", "u1", true));
        store.append(record("r4", 400, AuditAction.CREATE, "gateway", "g4", "u1", true));

        assertThat(store.deleteOlderThan(350, 2)).isEqualTo(2);
        assertThat(store.search(new AuditQuery(null, null, null, null, null, null, null, 10, 0)))
                .extracting(AuditRecord::id)
                .containsExactly("r4", "r3");
        assertThat(store.deleteOlderThan(350, 2)).isEqualTo(1);
        assertThat(store.search(new AuditQuery(null, null, null, null, null, null, null, 10, 0)))
                .extracting(AuditRecord::id)
                .containsExactly("r4");
'''
new = '''        store.append(record("r1", 100, AuditAction.CREATE, "gateway", "g1", "u1", true));
        store.append(record("r2", 200, AuditAction.CREATE, "gateway", "g2", "u1", true));
        store.append(record("r3", 300, AuditAction.CREATE, "gateway", "g3", "u1", true));
        store.append(record("r4", 350, AuditAction.CREATE, "gateway", "g4", "u1", true));
        store.append(record("r5", 400, AuditAction.CREATE, "gateway", "g5", "u1", true));

        assertThat(store.deleteOlderThan(350, 2)).isEqualTo(2);
        assertThat(store.search(new AuditQuery(null, null, null, null, null, null, null, 10, 0)))
                .extracting(AuditRecord::id)
                .containsExactly("r5", "r4", "r3");
        assertThat(store.deleteOlderThan(350, 2)).isEqualTo(1);
        assertThat(store.search(new AuditQuery(null, null, null, null, null, null, null, 10, 0)))
                .extracting(AuditRecord::id)
                .containsExactly("r5", "r4");
        assertThat(store.deleteOlderThan(350, 2)).isZero();
'''
if old not in text:
    raise SystemExit("JDBC retention test block not found")
path.write_text(text.replace(old, new, 1))

settings_path = Path("core/src/test/java/icu/funkye/clever/audit/AuditRetentionSettingsTest.java")
settings = settings_path.read_text()
needle = '''        assertThatThrownBy(() -> AuditRetentionSettings.from(Map.of(
                "CLEVER_AUDIT_RETENTION_DAYS", "30", "CLEVER_AUDIT_RETENTION_MAX_BATCHES", "101")))
                .isInstanceOf(IllegalArgumentException.class);
'''
addition = needle + '''        assertThatThrownBy(() -> AuditRetentionSettings.from(Map.of(
                "CLEVER_AUDIT_RETENTION_DAYS", "30", "CLEVER_AUDIT_RETENTION_INTERVAL_SECONDS", "0")))
                .isInstanceOf(IllegalArgumentException.class);
'''
if needle not in settings:
    raise SystemExit("settings bound test insertion point not found")
settings_path.write_text(settings.replace(needle, addition, 1))
