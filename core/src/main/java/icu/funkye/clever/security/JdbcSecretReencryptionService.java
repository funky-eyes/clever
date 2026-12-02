package icu.funkye.clever.security;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Bounded, restartable re-encryption of the explicit JDBC SecretCipher inventory.
 *
 * <p>The inventory is deliberately compile-time fixed: encrypted-looking column names are never discovered or
 * supplied by callers. Each table/column batch is transactional. Domain versions/timestamps are left unchanged
 * because ciphertext rotation does not change the plaintext model. Concurrent domain writes are fenced by a
 * compare-and-swap predicate on the exact ciphertext that was selected.</p>
 */
public final class JdbcSecretReencryptionService implements SecretMaintenance {
    private static final List<SecretColumn> INVENTORY = List.of(
            new SecretColumn("clever_gateway", List.of("id"), "oauth_config_enc"),
            new SecretColumn("clever_gateway", List.of("id"), "add_headers_enc"),
            new SecretColumn("clever_llm_provider", List.of("id"), "secret_enc"),
            new SecretColumn("clever_llm_provider_account", List.of("id"), "secret_enc"),
            new SecretColumn("clever_a2a_agent", List.of("id"), "auth_config_enc"),
            new SecretColumn("clever_grpc_service", List.of("id"), "grpc_metadata_enc"),
            new SecretColumn("clever_grpc_stream_task", List.of("task_id"), "result_json_enc"),
            new SecretColumn("clever_local_tool", List.of("id"), "headers_enc"),
            new SecretColumn("clever_local_tool", List.of("id"), "auth_config_enc"),
            new SecretColumn("clever_oauth_token", List.of("gateway_id", "user_id"), "access_token_enc"),
            new SecretColumn("clever_oauth_token", List.of("gateway_id", "user_id"), "refresh_token_enc"),
            new SecretColumn("clever_oauth_state", List.of("state_hash"), "code_verifier_enc"),
            new SecretColumn(
                    "clever_oauth_registered_client", List.of("gateway_id", "issuer_hash"), "client_secret_enc"),
            new SecretColumn(
                    "clever_oauth_registered_client",
                    List.of("gateway_id", "issuer_hash"),
                    "registration_access_token_enc"),
            new SecretColumn(
                    "clever_oauth_exchange_token",
                    List.of("gateway_id", "user_id", "audience_hash", "exchange_key_hash"),
                    "access_token_enc"),
            new SecretColumn("clever_direct_mrtr_binding", List.of("id"), "upstream_state_enc"),
            new SecretColumn("clever_direct_mrtr_binding", List.of("id"), "input_requests_enc"),
            new SecretColumn("clever_provider_task_binding", List.of("id"), "provider_task_id_enc"),
            new SecretColumn("clever_task_binding", List.of("id"), "upstream_task_id_enc"),
            new SecretColumn("clever_notification_event", List.of("sequence"), "entity_key_enc"),
            new SecretColumn("clever_notification_event", List.of("sequence"), "payload_enc"),
            new SecretColumn("clever_notification_outbox", List.of("id"), "entity_key_enc"),
            new SecretColumn("clever_notification_outbox", List.of("id"), "payload_enc"));

    private final DataSource dataSource;
    private final SecretCipher secretCipher;
    private final ReencryptionObserver observer;

    public JdbcSecretReencryptionService(DataSource dataSource, SecretCipher secretCipher) {
        this(dataSource, secretCipher, ReencryptionObserver.NOOP);
    }

    JdbcSecretReencryptionService(DataSource dataSource, SecretCipher secretCipher, ReencryptionObserver observer) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.secretCipher = Objects.requireNonNull(secretCipher, "secretCipher");
        this.observer = Objects.requireNonNull(observer, "observer");
    }

    @Override
    public String currentKeyId() {
        return secretCipher.currentKeyId();
    }

    @Override
    public List<String> readableKeyIds() {
        return secretCipher.readableKeyIds();
    }

    @Override
    public long verifyDecryptableCount() throws Exception {
        return verifyDecryptable().encryptedValuesChecked();
    }

    @Override
    public SecretMaintenance.ReencryptSummary reencrypt(int maxRowsPerColumn) throws Exception {
        RotationReport report = reencryptBatch(maxRowsPerColumn);
        return new SecretMaintenance.ReencryptSummary(
                report.staleBefore(), report.scanned(), report.reencrypted(), report.conflicts(), report.staleAfter());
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
            throw new IllegalArgumentException(
                    "Secret migration is incomplete; stale envelopes must reach zero before narrowing the write fence");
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
    public List<ColumnStatus> inspect() throws Exception {
        String currentPrefix = secretCipher.currentEnvelopePrefix();
        ArrayList<ColumnStatus> result = new ArrayList<>(INVENTORY.size());
        try (Connection connection = dataSource.getConnection()) {
            for (SecretColumn spec : INVENTORY) {
                String sql = "SELECT COUNT(*) FROM " + spec.table() + " WHERE " + stalePredicate(spec);
                try (PreparedStatement ps = connection.prepareStatement(sql)) {
                    ps.setString(1, currentPrefix + "%");
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next())
                            throw new IllegalStateException(
                                    "Secret inventory count returned no row for " + spec.label());
                        result.add(new ColumnStatus(spec.table(), spec.column(), rs.getLong(1)));
                    }
                }
            }
        }
        return List.copyOf(result);
    }

    public long staleSecretCount() throws Exception {
        long total = 0;
        for (ColumnStatus status : inspect()) total = Math.addExact(total, status.staleCount());
        return total;
    }

    /** True when no persisted envelope still requires migration to the active key. This alone is not a key-retirement gate. */
    public boolean migrationComplete() throws Exception {
        return staleSecretCount() == 0;
    }

    /**
     * Explicit full integrity audit for retirement workflows. This is never run implicitly during startup.
     * Every non-empty SecretCipher value must decrypt with the configured current+historical keyring.
     */
    public IntegrityReport verifyDecryptable() throws Exception {
        long checked = 0;
        try (Connection connection = dataSource.getConnection()) {
            for (SecretColumn spec : INVENTORY) {
                String keys = String.join(",", spec.keyColumns());
                String sql = "SELECT " + keys + "," + spec.column() + " FROM " + spec.table() + " WHERE "
                        + spec.column() + " IS NOT NULL AND " + spec.column() + "<>'' ORDER BY " + keys;
                try (PreparedStatement ps = connection.prepareStatement(sql);
                        ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String encoded = rs.getString(spec.keyColumns().size() + 1);
                        secretCipher.decrypt(encoded);
                        checked = Math.addExact(checked, 1L);
                    }
                }
            }
        }
        return new IntegrityReport(checked);
    }

    /**
     * Rewrites at most {@code maxRowsPerColumn} stale rows for each inventory column.
     *
     * <p>A malformed/undecryptable ciphertext aborts and rolls back its current column batch. Batches already
     * committed for earlier columns remain safe and idempotent; a later invocation resumes from the remaining
     * stale inventory. CAS misses are reported as conflicts and are never overwritten.</p>
     */
    public RotationReport reencryptBatch(int maxRowsPerColumn) throws Exception {
        if (maxRowsPerColumn <= 0) throw new IllegalArgumentException("maxRowsPerColumn must be positive");
        long staleBefore = staleSecretCount();
        long scanned = 0;
        long reencrypted = 0;
        long conflicts = 0;
        for (SecretColumn spec : INVENTORY) {
            BatchResult batch = reencryptColumn(spec, maxRowsPerColumn);
            scanned = Math.addExact(scanned, batch.scanned());
            reencrypted = Math.addExact(reencrypted, batch.reencrypted());
            conflicts = Math.addExact(conflicts, batch.conflicts());
        }
        long staleAfter = staleSecretCount();
        return new RotationReport(staleBefore, scanned, reencrypted, conflicts, staleAfter);
    }

    private BatchResult reencryptColumn(SecretColumn spec, int maxRows) throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            boolean oldAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                List<SelectedRow> selected = selectStale(connection, spec, maxRows);
                ArrayList<Rewrite> rewrites = new ArrayList<>(selected.size());
                for (SelectedRow row : selected) {
                    String rewritten = secretCipher.reencryptIfNeeded(row.encoded());
                    if (!Objects.equals(rewritten, row.encoded())) rewrites.add(new Rewrite(row, rewritten));
                }

                long reencrypted = 0;
                long conflicts = 0;
                String updateSql = updateSql(spec);
                for (Rewrite rewrite : rewrites) {
                    observer.beforeCompareAndSwap(
                            spec.table(), spec.column(), rewrite.row().keyValues());
                    try (PreparedStatement update = connection.prepareStatement(updateSql)) {
                        int parameter = 1;
                        update.setString(parameter++, rewrite.rewritten());
                        for (Object key : rewrite.row().keyValues()) update.setObject(parameter++, key);
                        update.setString(parameter, rewrite.row().encoded());
                        int affected = update.executeUpdate();
                        if (affected == 1) reencrypted++;
                        else if (affected == 0) conflicts++;
                        else
                            throw new IllegalStateException(
                                    "Secret re-encryption CAS changed multiple rows for " + spec.label());
                    }
                }
                connection.commit();
                return new BatchResult(selected.size(), reencrypted, conflicts);
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/security/JdbcSecretReencryptionService.java:237", e);
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(oldAutoCommit);
            }
        }
    }

    private List<SelectedRow> selectStale(Connection connection, SecretColumn spec, int maxRows) throws Exception {
        String keys = String.join(",", spec.keyColumns());
        String sql = "SELECT " + keys + "," + spec.column() + " FROM " + spec.table() + " WHERE " + stalePredicate(spec)
                + " ORDER BY " + keys;
        ArrayList<SelectedRow> rows = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, secretCipher.currentEnvelopePrefix() + "%");
            ps.setMaxRows(maxRows);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ArrayList<Object> keyValues =
                            new ArrayList<>(spec.keyColumns().size());
                    for (int i = 0; i < spec.keyColumns().size(); i++) keyValues.add(rs.getObject(i + 1));
                    rows.add(new SelectedRow(
                            List.copyOf(keyValues),
                            rs.getString(spec.keyColumns().size() + 1)));
                }
            }
        }
        return List.copyOf(rows);
    }

    private static String stalePredicate(SecretColumn spec) {
        return spec.column() + " IS NOT NULL AND " + spec.column() + "<>'' AND " + spec.column() + " NOT LIKE ?";
    }

    private static String updateSql(SecretColumn spec) {
        StringBuilder sql = new StringBuilder("UPDATE ")
                .append(spec.table())
                .append(" SET ")
                .append(spec.column())
                .append("=?");
        if ("clever_notification_outbox".equals(spec.table())) {
            // A successful ciphertext rewrite repairs one concrete outbox row. Make it immediately eligible for
            // dispatch again instead of forcing operators to wait for the prior poison backoff to expire.
            sql.append(",next_attempt_at=0,last_error=NULL");
        }
        sql.append(" WHERE ");
        for (int i = 0; i < spec.keyColumns().size(); i++) {
            if (i > 0) sql.append(" AND ");
            sql.append(spec.keyColumns().get(i)).append("=?");
        }
        return sql.append(" AND ").append(spec.column()).append("=?").toString();
    }

    private int applyWriteFence(List<String> allowedKeyIds, boolean allowLegacyV1) throws Exception {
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
                        statement.execute("ALTER TABLE " + spec.table() + " ADD CONSTRAINT " + desired + " CHECK ("
                                + expression + ")");
                    } catch (java.sql.SQLException addFailure) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/security/JdbcSecretReencryptionService.java:307",
                                addFailure);
                        // A concurrent maintenance caller may have installed the identical desired fence after our
                        // metadata snapshot. Treat that race as idempotent only when the exact managed constraint
                        // is now visible; never suppress a validation or syntax failure.
                        if (!managedConstraintExists(connection, spec, desired)) throw addFailure;
                    }
                }
                // Remove superseded managed fences only after the desired fence exists and has validated.
                for (String previous : existing) {
                    if (previous.equalsIgnoreCase(desired)) continue;
                    dropManagedConstraint(connection, dialect, spec, previous);
                }
            }
        }
        return INVENTORY.size();
    }

    private static List<String> normalizedKeyIds(List<String> values) {
        if (values == null || values.isEmpty())
            throw new IllegalArgumentException("At least one encryption key-id is required");
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String value : values) {
            String id = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
            if (!id.matches("[0-9a-f]{12}"))
                throw new IllegalArgumentException("Invalid encryption key-id fingerprint");
            unique.add(id);
        }
        ArrayList<String> sorted = new ArrayList<>(unique);
        sorted.sort(Comparator.naturalOrder());
        return List.copyOf(sorted);
    }

    private static String fenceExpression(String column, List<String> allowedKeyIds, boolean allowLegacyV1) {
        StringBuilder expression = new StringBuilder(column)
                .append(" IS NULL OR CHAR_LENGTH(")
                .append(column)
                .append(")=0 ");
        if (allowLegacyV1) expression.append("OR ").append(column).append(" LIKE 'v1:%' ");
        for (String id : allowedKeyIds) {
            expression
                    .append("OR ")
                    .append(column)
                    .append(" LIKE 'v2:")
                    .append(id)
                    .append(":%' ");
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
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/security/JdbcSecretReencryptionService.java:368", e);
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

    private static List<String> managedConstraints(Connection connection, SecretColumn spec, String prefix)
            throws Exception {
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

    private static boolean managedConstraintExists(Connection connection, SecretColumn spec, String constraint)
            throws Exception {
        String prefix = managedConstraintPrefix(spec);
        return managedConstraints(connection, spec, prefix).stream()
                .anyMatch(name -> name.equalsIgnoreCase(constraint));
    }

    private static void dropManagedConstraint(
            Connection connection, String dialect, SecretColumn spec, String constraint) throws Exception {
        String table = spec.table();
        if (!table.matches("[a-z0-9_]+") || !constraint.matches("ck_csec_[0-9a-f]{12}_[0-9a-f]{8}")) {
            throw new IllegalStateException("Refusing unsafe secret fence identifier");
        }
        String operation = "mysql".equals(dialect) ? " DROP CHECK " : " DROP CONSTRAINT ";
        try (Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE " + table + operation + constraint);
        } catch (java.sql.SQLException dropFailure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/security/JdbcSecretReencryptionService.java:431",
                    dropFailure);
            // Another caller may have removed the same superseded fence after our snapshot. Suppress only that
            // converged state; all other DDL failures remain visible to the operator.
            if (managedConstraintExists(connection, spec, constraint)) throw dropFailure;
        }
    }

    public record ColumnStatus(String table, String column, long staleCount) {
        public ColumnStatus {
            Objects.requireNonNull(table, "table");
            Objects.requireNonNull(column, "column");
            if (staleCount < 0) throw new IllegalArgumentException("staleCount must be non-negative");
        }
    }

    public record IntegrityReport(long encryptedValuesChecked) {
        public IntegrityReport {
            if (encryptedValuesChecked < 0)
                throw new IllegalArgumentException("encryptedValuesChecked must be non-negative");
        }
    }

    public record RotationReport(long staleBefore, long scanned, long reencrypted, long conflicts, long staleAfter) {
        public RotationReport {
            if (staleBefore < 0 || scanned < 0 || reencrypted < 0 || conflicts < 0 || staleAfter < 0) {
                throw new IllegalArgumentException("Secret rotation counters must be non-negative");
            }
        }

        public boolean complete() {
            return staleAfter == 0;
        }
    }

    private record SecretColumn(String table, List<String> keyColumns, String column) {
        private SecretColumn {
            Objects.requireNonNull(table, "table");
            keyColumns = List.copyOf(keyColumns);
            if (keyColumns.isEmpty()) throw new IllegalArgumentException("Secret inventory key must not be empty");
            Objects.requireNonNull(column, "column");
            if (!table.matches("[a-z0-9_]+")
                    || !column.matches("[a-z0-9_]+")
                    || keyColumns.stream().anyMatch(key -> key == null || !key.matches("[a-z0-9_]+"))) {
                throw new IllegalArgumentException(
                        "Secret inventory identifiers must be compile-time-safe SQL identifiers");
            }
        }

        private String label() {
            return table + "." + column;
        }
    }

    private record SelectedRow(List<Object> keyValues, String encoded) {}

    private record Rewrite(SelectedRow row, String rewritten) {}

    private record BatchResult(long scanned, long reencrypted, long conflicts) {}
}

@FunctionalInterface
interface ReencryptionObserver {
    ReencryptionObserver NOOP = (table, column, keyValues) -> {};

    void beforeCompareAndSwap(String table, String column, List<Object> keyValues) throws Exception;
}
