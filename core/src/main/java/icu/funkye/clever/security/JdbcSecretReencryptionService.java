package icu.funkye.clever.security;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;

/**
 * Bounded, restartable re-encryption of the explicit JDBC SecretCipher inventory.
 *
 * <p>The inventory is deliberately compile-time fixed: encrypted-looking column names are never discovered or
 * supplied by callers. Each table/column batch is transactional. Domain versions/timestamps are left unchanged
 * because ciphertext rotation does not change the plaintext model. Concurrent domain writes are fenced by a
 * compare-and-swap predicate on the exact ciphertext that was selected.</p>
 */
public final class JdbcSecretReencryptionService {
    private static final List<SecretColumn> INVENTORY = List.of(
            new SecretColumn("clever_gateway", List.of("id"), "oauth_config_enc"),
            new SecretColumn("clever_gateway", List.of("id"), "add_headers_enc"),
            new SecretColumn("clever_a2a_agent", List.of("id"), "auth_config_enc"),
            new SecretColumn("clever_grpc_service", List.of("id"), "grpc_metadata_enc"),
            new SecretColumn("clever_grpc_stream_task", List.of("task_id"), "result_json_enc"),
            new SecretColumn("clever_local_tool", List.of("id"), "headers_enc"),
            new SecretColumn("clever_local_tool", List.of("id"), "auth_config_enc"),
            new SecretColumn("clever_oauth_token", List.of("gateway_id", "user_id"), "access_token_enc"),
            new SecretColumn("clever_oauth_token", List.of("gateway_id", "user_id"), "refresh_token_enc"),
            new SecretColumn("clever_oauth_state", List.of("state_hash"), "code_verifier_enc"),
            new SecretColumn("clever_oauth_registered_client", List.of("gateway_id", "issuer_hash"), "client_secret_enc"),
            new SecretColumn("clever_oauth_registered_client", List.of("gateway_id", "issuer_hash"), "registration_access_token_enc"),
            new SecretColumn("clever_oauth_exchange_token",
                    List.of("gateway_id", "user_id", "audience_hash", "exchange_key_hash"), "access_token_enc"),
            new SecretColumn("clever_provider_task_binding", List.of("id"), "provider_task_id_enc"),
            new SecretColumn("clever_task_binding", List.of("id"), "upstream_task_id_enc"),
            new SecretColumn("clever_notification_event", List.of("sequence"), "entity_key_enc"),
            new SecretColumn("clever_notification_event", List.of("sequence"), "payload_enc")
    );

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
                        if (!rs.next()) throw new IllegalStateException("Secret inventory count returned no row for " + spec.label());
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
                String sql = "SELECT " + keys + "," + spec.column() + " FROM " + spec.table()
                        + " WHERE " + spec.column() + " IS NOT NULL AND " + spec.column() + "<>'' ORDER BY " + keys;
                try (PreparedStatement ps = connection.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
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
                    observer.beforeCompareAndSwap(spec.table(), spec.column(), rewrite.row().keyValues());
                    try (PreparedStatement update = connection.prepareStatement(updateSql)) {
                        int parameter = 1;
                        update.setString(parameter++, rewrite.rewritten());
                        for (Object key : rewrite.row().keyValues()) update.setObject(parameter++, key);
                        update.setString(parameter, rewrite.row().encoded());
                        int affected = update.executeUpdate();
                        if (affected == 1) reencrypted++;
                        else if (affected == 0) conflicts++;
                        else throw new IllegalStateException("Secret re-encryption CAS changed multiple rows for " + spec.label());
                    }
                }
                connection.commit();
                return new BatchResult(selected.size(), reencrypted, conflicts);
            } catch (Exception e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(oldAutoCommit);
            }
        }
    }

    private List<SelectedRow> selectStale(Connection connection, SecretColumn spec, int maxRows) throws Exception {
        String keys = String.join(",", spec.keyColumns());
        String sql = "SELECT " + keys + "," + spec.column() + " FROM " + spec.table()
                + " WHERE " + stalePredicate(spec) + " ORDER BY " + keys;
        ArrayList<SelectedRow> rows = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, secretCipher.currentEnvelopePrefix() + "%");
            ps.setMaxRows(maxRows);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ArrayList<Object> keyValues = new ArrayList<>(spec.keyColumns().size());
                    for (int i = 0; i < spec.keyColumns().size(); i++) keyValues.add(rs.getObject(i + 1));
                    rows.add(new SelectedRow(List.copyOf(keyValues), rs.getString(spec.keyColumns().size() + 1)));
                }
            }
        }
        return List.copyOf(rows);
    }

    private static String stalePredicate(SecretColumn spec) {
        return spec.column() + " IS NOT NULL AND " + spec.column() + "<>'' AND " + spec.column() + " NOT LIKE ?";
    }

    private static String updateSql(SecretColumn spec) {
        StringBuilder sql = new StringBuilder("UPDATE ").append(spec.table()).append(" SET ")
                .append(spec.column()).append("=? WHERE ");
        for (int i = 0; i < spec.keyColumns().size(); i++) {
            if (i > 0) sql.append(" AND ");
            sql.append(spec.keyColumns().get(i)).append("=?");
        }
        return sql.append(" AND ").append(spec.column()).append("=?").toString();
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
            if (encryptedValuesChecked < 0) throw new IllegalArgumentException("encryptedValuesChecked must be non-negative");
        }
    }

    public record RotationReport(long staleBefore, long scanned, long reencrypted, long conflicts, long staleAfter) {
        public RotationReport {
            if (staleBefore < 0 || scanned < 0 || reencrypted < 0 || conflicts < 0 || staleAfter < 0) {
                throw new IllegalArgumentException("Secret rotation counters must be non-negative");
            }
        }

        public boolean complete() { return staleAfter == 0; }
    }

    private record SecretColumn(String table, List<String> keyColumns, String column) {
        private SecretColumn {
            Objects.requireNonNull(table, "table");
            keyColumns = List.copyOf(keyColumns);
            if (keyColumns.isEmpty()) throw new IllegalArgumentException("Secret inventory key must not be empty");
            Objects.requireNonNull(column, "column");
        }
        private String label() { return table + "." + column; }
    }

    private record SelectedRow(List<Object> keyValues, String encoded) {}
    private record Rewrite(SelectedRow row, String rewritten) {}
    private record BatchResult(long scanned, long reencrypted, long conflicts) {}
}

@FunctionalInterface
interface ReencryptionObserver {
    ReencryptionObserver NOOP = (table, column, keyValues) -> { };
    void beforeCompareAndSwap(String table, String column, List<Object> keyValues) throws Exception;
}
