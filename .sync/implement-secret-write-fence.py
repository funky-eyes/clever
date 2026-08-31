from pathlib import Path

ROOT = Path('.')

# Expose only non-secret key fingerprints needed for operational fencing.
cipher_path = ROOT / 'core/src/main/java/icu/funkye/clever/security/SecretCipher.java'
cipher = cipher_path.read_text()
needle = '''    public String currentEnvelopePrefix() {\n        if (current == null) throw new IllegalStateException(\n                "CLEVER_ENCRYPTION_KEY is required to inspect persisted credentials");\n        return V2_PREFIX + current.id() + ":";\n    }\n\n    public String encrypt(String plaintext) {\n'''
replacement = '''    public String currentEnvelopePrefix() {\n        if (current == null) throw new IllegalStateException(\n                "CLEVER_ENCRYPTION_KEY is required to inspect persisted credentials");\n        return V2_PREFIX + current.id() + ":";\n    }\n\n    /** Active key fingerprint only; key material is never exposed. */\n    public String currentKeyId() {\n        if (current == null) throw new IllegalStateException(\n                "CLEVER_ENCRYPTION_KEY is required to inspect persisted credentials");\n        return current.id();\n    }\n\n    /** Readable key fingerprints in deterministic current-first order; key material is never exposed. */\n    public List<String> readableKeyIds() {\n        if (current == null) throw new IllegalStateException(\n                "CLEVER_ENCRYPTION_KEY is required to inspect persisted credentials");\n        return readers.stream().map(KeyEntry::id).toList();\n    }\n\n    public String encrypt(String plaintext) {\n'''
if needle not in cipher:
    raise SystemExit('SecretCipher key-id insertion point changed')
cipher_path.write_text(cipher.replace(needle, replacement, 1))

interface_path = ROOT / 'core/src/main/java/icu/funkye/clever/security/SecretMaintenance.java'
if interface_path.exists():
    raise SystemExit('SecretMaintenance already exists')
interface_path.write_text(r'''package icu.funkye.clever.security;

import java.util.List;

/** Optional storage capability for explicit secret rotation maintenance. */
public interface SecretMaintenance {
    String currentKeyId();
    List<String> readableKeyIds();
    long staleSecretCount() throws Exception;
    boolean migrationComplete() throws Exception;
    long verifyDecryptableCount() throws Exception;
    ReencryptSummary reencrypt(int maxRowsPerColumn) throws Exception;
    WriteFenceResult widenWriteFenceToConfiguredKeyring() throws Exception;
    WriteFenceResult narrowWriteFenceToCurrent() throws Exception;

    record ReencryptSummary(long staleBefore, long scanned, long reencrypted, long conflicts, long staleAfter) {
        public ReencryptSummary {
            if (staleBefore < 0 || scanned < 0 || reencrypted < 0 || conflicts < 0 || staleAfter < 0) {
                throw new IllegalArgumentException("Secret re-encryption counters must be non-negative");
            }
        }
        public boolean complete() { return staleAfter == 0; }
    }

    /**
     * Result of an explicitly requested database write-fence transition.
     * retirementReady is true only after current-only constraints are installed and a post-fence integrity audit passes.
     */
    record WriteFenceResult(String mode, List<String> allowedKeyIds, boolean legacyV1Allowed,
                            int protectedColumns, long encryptedValuesChecked, boolean retirementReady) {
        public WriteFenceResult {
            if (mode == null || mode.isBlank()) throw new IllegalArgumentException("mode is required");
            allowedKeyIds = List.copyOf(allowedKeyIds);
            if (protectedColumns < 0 || encryptedValuesChecked < 0) {
                throw new IllegalArgumentException("Write-fence counters must be non-negative");
            }
        }
    }
}
''')

service_path = ROOT / 'core/src/main/java/icu/funkye/clever/security/JdbcSecretReencryptionService.java'
service = service_path.read_text()
service = service.replace(
'''import java.sql.ResultSet;\nimport java.util.ArrayList;\nimport java.util.List;\nimport java.util.Objects;\n''',
'''import java.sql.ResultSet;\nimport java.sql.Statement;\nimport java.nio.charset.StandardCharsets;\nimport java.security.MessageDigest;\nimport java.util.ArrayList;\nimport java.util.Comparator;\nimport java.util.LinkedHashSet;\nimport java.util.List;\nimport java.util.Locale;\nimport java.util.Objects;\nimport java.util.Set;\n''', 1)
service = service.replace(
'''public final class JdbcSecretReencryptionService {\n''',
'''public final class JdbcSecretReencryptionService implements SecretMaintenance {\n''', 1)
# Public capability adapters and fence methods go after constructor.
needle = '''    JdbcSecretReencryptionService(DataSource dataSource, SecretCipher secretCipher, ReencryptionObserver observer) {\n        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");\n        this.secretCipher = Objects.requireNonNull(secretCipher, "secretCipher");\n        this.observer = Objects.requireNonNull(observer, "observer");\n    }\n\n    /** Returns one non-secret stale-envelope count for every explicitly supported encrypted column. */\n'''
insert = r'''    JdbcSecretReencryptionService(DataSource dataSource, SecretCipher secretCipher, ReencryptionObserver observer) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.secretCipher = Objects.requireNonNull(secretCipher, "secretCipher");
        this.observer = Objects.requireNonNull(observer, "observer");
    }

    @Override public String currentKeyId() { return secretCipher.currentKeyId(); }
    @Override public List<String> readableKeyIds() { return secretCipher.readableKeyIds(); }

    @Override
    public long verifyDecryptableCount() throws Exception {
        return verifyDecryptable().encryptedValuesChecked();
    }

    @Override
    public SecretMaintenance.ReencryptSummary reencrypt(int maxRowsPerColumn) throws Exception {
        RotationReport report = reencryptBatch(maxRowsPerColumn);
        return new SecretMaintenance.ReencryptSummary(report.staleBefore(), report.scanned(), report.reencrypted(),
                report.conflicts(), report.staleAfter());
    }

    /**
     * Installs a transition fence that accepts legacy v1 plus every configured v2 reader key.
     * This is the safe state while a rolling key rotation is in progress.
     */
    @Override
    public SecretMaintenance.WriteFenceResult widenWriteFenceToConfiguredKeyring() throws Exception {
        List<String> allowed = normalizedKeyIds(secretCipher.readableKeyIds());
        int protectedColumns = applyWriteFence(allowed, true);
        return new SecretMaintenance.WriteFenceResult("keyring", allowed, true, protectedColumns, 0, false);
    }

    /**
     * Narrows every encrypted column to the active v2 key only. The transition is add-before-drop: the new
     * constraint must validate successfully before any older Clever-managed fence is removed. A legacy writer
     * racing this operation therefore either makes the new CHECK fail while the old fence remains, or is rejected
     * by the newly installed current-only fence. There is no DROP-then-ADD protection gap.
     */
    @Override
    public SecretMaintenance.WriteFenceResult narrowWriteFenceToCurrent() throws Exception {
        if (!migrationComplete()) {
            throw new IllegalArgumentException("Secret migration is incomplete; stale envelopes must reach zero before narrowing the write fence");
        }
        verifyDecryptable();
        List<String> allowed = List.of(secretCipher.currentKeyId());
        int protectedColumns = applyWriteFence(allowed, false);
        if (!migrationComplete()) {
            throw new IllegalStateException("Stale secret appeared while installing the current-key write fence");
        }
        long checked = verifyDecryptable().encryptedValuesChecked();
        return new SecretMaintenance.WriteFenceResult("current", allowed, false, protectedColumns, checked, true);
    }

    /** Returns one non-secret stale-envelope count for every explicitly supported encrypted column. */
'''
if needle not in service:
    raise SystemExit('service capability insertion point changed')
service = service.replace(needle, insert, 1)
# Add fence implementation before records.
marker = '''    public record ColumnStatus(String table, String column, long staleCount) {\n'''
fence_impl = r'''    private int applyWriteFence(List<String> allowedKeyIds, boolean allowLegacyV1) throws Exception {
        List<String> ids = normalizedKeyIds(allowedKeyIds);
        String policyHash = shortHash((allowLegacyV1 ? "v1|" : "v2|") + String.join(",", ids), 8);
        try (Connection connection = dataSource.getConnection()) {
            String dialect = detectFenceDialect(connection);
            for (SecretColumn spec : INVENTORY) {
                String prefix = managedConstraintPrefix(spec);
                String desired = prefix + policyHash;
                List<String> existing = managedConstraints(connection, spec, prefix);
                if (existing.stream().noneMatch(name -> name.equalsIgnoreCase(desired))) {
                    String expression = fenceExpression(spec.column(), ids, allowLegacyV1);
                    try (Statement statement = connection.createStatement()) {
                        statement.execute("ALTER TABLE " + spec.table() + " ADD CONSTRAINT " + desired + " CHECK (" + expression + ")");
                    }
                }
                // Remove superseded managed fences only after the desired fence exists and has validated.
                for (String previous : existing) {
                    if (previous.equalsIgnoreCase(desired)) continue;
                    dropManagedConstraint(connection, dialect, spec.table(), previous);
                }
            }
        }
        return INVENTORY.size();
    }

    private static List<String> normalizedKeyIds(List<String> values) {
        if (values == null || values.isEmpty()) throw new IllegalArgumentException("At least one encryption key-id is required");
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String value : values) {
            String id = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
            if (!id.matches("[0-9a-f]{12}")) throw new IllegalArgumentException("Invalid encryption key-id fingerprint");
            unique.add(id);
        }
        ArrayList<String> sorted = new ArrayList<>(unique);
        sorted.sort(Comparator.naturalOrder());
        return List.copyOf(sorted);
    }

    private static String fenceExpression(String column, List<String> allowedKeyIds, boolean allowLegacyV1) {
        StringBuilder expression = new StringBuilder(column).append(" IS NULL OR ").append(column).append("='' ");
        if (allowLegacyV1) expression.append("OR ").append(column).append(" LIKE 'v1:%' ");
        for (String id : allowedKeyIds) {
            expression.append("OR ").append(column).append(" LIKE 'v2:").append(id).append(":%' ");
        }
        return expression.toString().trim();
    }

    private static String managedConstraintPrefix(SecretColumn spec) {
        return "ck_csec_" + shortHash(spec.table() + "." + spec.column(), 12) + "_";
    }

    private static String shortHash(String value, int hexChars) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            String hex = java.util.HexFormat.of().formatHex(digest);
            return hex.substring(0, hexChars);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to fingerprint secret fence", e);
        }
    }

    private static String detectFenceDialect(Connection connection) throws Exception {
        String product = connection.getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT);
        if (product.contains("mysql") || product.contains("mariadb")) return "mysql";
        if (product.contains("postgresql")) return "postgresql";
        if (product.equals("h2") || product.contains("h2")) return "h2";
        throw new IllegalStateException("Secret write fencing is unsupported for JDBC product: "
                + connection.getMetaData().getDatabaseProductName());
    }

    private static List<String> managedConstraints(Connection connection, SecretColumn spec, String prefix) throws Exception {
        String scope = connection.getSchema();
        if (scope == null || scope.isBlank()) scope = connection.getCatalog();
        String sql = scope == null || scope.isBlank()
                ? "SELECT constraint_name FROM information_schema.table_constraints "
                    + "WHERE LOWER(table_name)=LOWER(?) AND constraint_type='CHECK'"
                : "SELECT constraint_name FROM information_schema.table_constraints "
                    + "WHERE LOWER(table_schema)=LOWER(?) AND LOWER(table_name)=LOWER(?) AND constraint_type='CHECK'";
        ArrayList<String> result = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            int i = 1;
            if (scope != null && !scope.isBlank()) ps.setString(i++, scope);
            ps.setString(i, spec.table());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString(1);
                    if (name == null) continue;
                    String normalized = name.toLowerCase(Locale.ROOT);
                    if (!normalized.startsWith(prefix)) continue;
                    if (!normalized.matches("ck_csec_[0-9a-f]{12}_[0-9a-f]{8}")) {
                        throw new IllegalStateException("Refusing to manage unexpected secret fence identifier");
                    }
                    result.add(normalized);
                }
            }
        }
        result.sort(String::compareTo);
        return List.copyOf(result);
    }

    private static void dropManagedConstraint(Connection connection, String dialect, String table, String constraint)
            throws Exception {
        if (!table.matches("[a-z0-9_]+") || !constraint.matches("ck_csec_[0-9a-f]{12}_[0-9a-f]{8}")) {
            throw new IllegalStateException("Refusing unsafe secret fence identifier");
        }
        String operation = "mysql".equals(dialect) ? " DROP CHECK " : " DROP CONSTRAINT ";
        try (Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE " + table + operation + constraint);
        }
    }

'''
if marker not in service:
    raise SystemExit('service fence insertion point changed')
service = service.replace(marker, fence_impl + marker, 1)
# Ensure inventory identifiers are fixed-safe constants.
service = service.replace(
'''            Objects.requireNonNull(table, "table");\n            keyColumns = List.copyOf(keyColumns);\n            if (keyColumns.isEmpty()) throw new IllegalArgumentException("Secret inventory key must not be empty");\n            Objects.requireNonNull(column, "column");\n''',
'''            Objects.requireNonNull(table, "table");\n            keyColumns = List.copyOf(keyColumns);\n            if (keyColumns.isEmpty()) throw new IllegalArgumentException("Secret inventory key must not be empty");\n            Objects.requireNonNull(column, "column");\n            if (!table.matches("[a-z0-9_]+") || !column.matches("[a-z0-9_]+")\n                    || keyColumns.stream().anyMatch(key -> key == null || !key.matches("[a-z0-9_]+"))) {\n                throw new IllegalArgumentException("Secret inventory identifiers must be compile-time-safe SQL identifiers");\n            }\n''', 1)
service_path.write_text(service)

# Register the optional maintenance capability only when encryption is configured.
module_path = ROOT / 'core/src/main/java/icu/funkye/clever/persistence/CoreJdbcStoreModule.java'
module = module_path.read_text()
module = module.replace(
'''import icu.funkye.clever.registry.RegistryStore;\n''',
'''import icu.funkye.clever.registry.RegistryStore;\nimport icu.funkye.clever.security.JdbcSecretReencryptionService;\nimport icu.funkye.clever.security.SecretMaintenance;\n''', 1)
old = '''        stores.add(RegistryStore.class, new JdbcRegistryStore(context.dataSource(), context.secretCipher()))\n                .add(ServerStore.class, new JdbcServerStore(context.dataSource()))\n                .add(TaskStore.class, new JdbcTaskStore(context.dataSource(), context.secretCipher()))\n                .add(NotificationJournal.class, new JdbcNotificationJournal(context.dataSource(), context.secretCipher()))\n                .add(ApiTokenStore.class, new JdbcApiTokenStore(context.dataSource()))\n                .add(IdentityStore.class, new JdbcIdentityStore(context.dataSource()))\n                .add(AuditTrailStore.class, new JdbcAuditTrailStore(context.dataSource()))\n                .add(ImportStatusStore.class, new JdbcImportStatusStore(context.dataSource()));\n'''
new = '''        stores.add(RegistryStore.class, new JdbcRegistryStore(context.dataSource(), context.secretCipher()))\n                .add(ServerStore.class, new JdbcServerStore(context.dataSource()))\n                .add(TaskStore.class, new JdbcTaskStore(context.dataSource(), context.secretCipher()))\n                .add(NotificationJournal.class, new JdbcNotificationJournal(context.dataSource(), context.secretCipher()))\n                .add(ApiTokenStore.class, new JdbcApiTokenStore(context.dataSource()))\n                .add(IdentityStore.class, new JdbcIdentityStore(context.dataSource()))\n                .add(AuditTrailStore.class, new JdbcAuditTrailStore(context.dataSource()))\n                .add(ImportStatusStore.class, new JdbcImportStatusStore(context.dataSource()));\n        if (context.secretCipher().configured()) {\n            stores.add(SecretMaintenance.class,\n                    new JdbcSecretReencryptionService(context.dataSource(), context.secretCipher()));\n        }\n'''
if old not in module:
    raise SystemExit('CoreJdbcStoreModule register block changed')
module_path.write_text(module.replace(old, new, 1))

# H2 regression: widening accepts legacy writers; current-only narrowing fences both v1 and historical-v2 writes.
test_path = ROOT / 'core/src/test/java/icu/funkye/clever/security/JdbcSecretReencryptionServiceTest.java'
test = test_path.read_text()
needle = '''    @Test\n    void compareAndSwapDoesNotClobberAConcurrentCredentialWrite() throws Exception {\n'''
new_test = r'''    @Test
    void databaseWriteFenceSupportsRollingKeyringThenFencesLegacyWritersForRetirement() throws Exception {
        DataSource ds = dataSource("secret-write-fence");
        SecretCipher oldCipher = SecretCipher.forTest(OLD);
        SecretCipher rotated = SecretCipher.forTest(NEW, OLD);
        migrateAndInsertPrincipal(ds);
        insertGateway(ds, "gateway-1", rotated.encrypt("current-secret"), null);
        JdbcSecretReencryptionService service = new JdbcSecretReencryptionService(ds, rotated);

        SecretMaintenance.WriteFenceResult wide = service.widenWriteFenceToConfiguredKeyring();
        assertThat(wide.mode()).isEqualTo("keyring");
        assertThat(wide.legacyV1Allowed()).isTrue();
        assertThat(wide.protectedColumns()).isEqualTo(17);
        assertThat(wide.retirementReady()).isFalse();
        setGatewaySecret(ds, "gateway-1", oldCipher.encrypt("historical-v2"));
        setGatewaySecret(ds, "gateway-1", legacyV1(OLD, "historical-v1"));

        assertThat(service.reencryptBatch(100).staleAfter()).isZero();
        SecretMaintenance.WriteFenceResult narrow = service.narrowWriteFenceToCurrent();
        assertThat(narrow.mode()).isEqualTo("current");
        assertThat(narrow.allowedKeyIds()).containsExactly(rotated.currentKeyId());
        assertThat(narrow.legacyV1Allowed()).isFalse();
        assertThat(narrow.protectedColumns()).isEqualTo(17);
        assertThat(narrow.retirementReady()).isTrue();

        assertThatThrownBy(() -> setGatewaySecret(ds, "gateway-1", oldCipher.encrypt("blocked-old-v2")))
                .isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> setGatewaySecret(ds, "gateway-1", legacyV1(OLD, "blocked-v1")))
                .isInstanceOf(SQLException.class);
        setGatewaySecret(ds, "gateway-1", rotated.encrypt("allowed-current"));
        assertEncryptedValue(ds, rotated, "SELECT oauth_config_enc FROM clever_gateway WHERE id='gateway-1'",
                "allowed-current");

        // Reapplying current-only is idempotent and never creates a DROP/ADD gap.
        assertThat(service.narrowWriteFenceToCurrent().retirementReady()).isTrue();
    }

'''
if needle not in test:
    raise SystemExit('write-fence test insertion point changed')
test = test.replace(needle, new_test + needle, 1)
helper_marker = '''    private static void assertEncryptedValue(DataSource ds, SecretCipher cipher, String sql, String plaintext)\n            throws Exception {\n'''
helper = r'''    private static void setGatewaySecret(DataSource ds, String id, String encoded) throws Exception {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(
                "UPDATE clever_gateway SET oauth_config_enc=? WHERE id=?")) {
            ps.setString(1, encoded);
            ps.setString(2, id);
            if (ps.executeUpdate() != 1) throw new SQLException("gateway secret update affected unexpected row count");
        }
    }

'''
if helper_marker not in test:
    raise SystemExit('test helper insertion point changed')
test_path.write_text(test.replace(helper_marker, helper + helper_marker, 1))

# Exercise ADD-before-DROP fence DDL on both real engines in the existing exact two-test matrix.
cross_path = ROOT / 'core/src/test/java/icu/funkye/clever/persistence/JdbcCrossDatabaseIntegrationTest.java'
cross = cross_path.read_text()
marker = '''            assertThat(reencryption.verifyDecryptable().encryptedValuesChecked()).isGreaterThanOrEqualTo(1);\n            try (PreparedStatement verify = connection.prepareStatement(\n                    "SELECT access_token_enc FROM clever_oauth_token WHERE gateway_id=? AND user_id=?")) {\n'''
replacement = '''            assertThat(reencryption.verifyDecryptable().encryptedValuesChecked()).isGreaterThanOrEqualTo(1);\n            assertThat(reencryption.widenWriteFenceToConfiguredKeyring().protectedColumns()).isEqualTo(17);\n            try (PreparedStatement legacyWrite = connection.prepareStatement(\n                    "UPDATE clever_oauth_token SET access_token_enc=? WHERE gateway_id=? AND user_id=?")) {\n                legacyWrite.setString(1, legacyV1(encryptionKey, "portable-access-secret"));\n                legacyWrite.setString(2, gatewayId);\n                legacyWrite.setString(3, userId);\n                assertThat(legacyWrite.executeUpdate()).isEqualTo(1);\n            }\n            assertThat(reencryption.reencryptBatch(32).staleAfter()).isZero();\n            assertThat(reencryption.narrowWriteFenceToCurrent().retirementReady()).isTrue();\n            try (PreparedStatement blockedLegacyWrite = connection.prepareStatement(\n                    "UPDATE clever_oauth_token SET access_token_enc=? WHERE gateway_id=? AND user_id=?")) {\n                blockedLegacyWrite.setString(1, legacyV1(encryptionKey, "must-be-blocked"));\n                blockedLegacyWrite.setString(2, gatewayId);\n                blockedLegacyWrite.setString(3, userId);\n                assertThatThrownBy(blockedLegacyWrite::executeUpdate).isInstanceOf(SQLException.class);\n            }\n            try (PreparedStatement verify = connection.prepareStatement(\n                    "SELECT access_token_enc FROM clever_oauth_token WHERE gateway_id=? AND user_id=?")) {\n'''
if marker not in cross:
    raise SystemExit('real-db fence insertion point changed')
cross_path.write_text(cross.replace(marker, replacement, 1))

print('implemented explicit SecretMaintenance capability and add-before-drop database write fences')
