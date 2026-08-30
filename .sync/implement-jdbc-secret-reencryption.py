from pathlib import Path

ROOT = Path('.')

cipher_path = ROOT / 'core/src/main/java/icu/funkye/clever/security/SecretCipher.java'
cipher = cipher_path.read_text()
needle = '''    public boolean configured() { return current != null; }\n\n    public String encrypt(String plaintext) {\n'''
replacement = '''    public boolean configured() { return current != null; }\n\n    /** Non-secret marker used by maintenance code to identify envelopes already written with the active key. */\n    public String currentEnvelopePrefix() {\n        if (current == null) throw new IllegalStateException(\n                "CLEVER_ENCRYPTION_KEY is required to inspect persisted credentials");\n        return V2_PREFIX + current.id() + ":";\n    }\n\n    public String encrypt(String plaintext) {\n'''
if needle not in cipher:
    raise SystemExit('SecretCipher insertion point changed')
cipher = cipher.replace(needle, replacement, 1)
cipher_path.write_text(cipher)

service_path = ROOT / 'core/src/main/java/icu/funkye/clever/security/JdbcSecretReencryptionService.java'
if service_path.exists():
    raise SystemExit('JdbcSecretReencryptionService already exists')
service_path.write_text(r'''package icu.funkye.clever.security;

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

    public boolean rotationComplete() throws Exception {
        return staleSecretCount() == 0;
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
''')

test_path = ROOT / 'core/src/test/java/icu/funkye/clever/security/JdbcSecretReencryptionServiceTest.java'
if test_path.exists():
    raise SystemExit('JdbcSecretReencryptionServiceTest already exists')
test_path.write_text(r'''package icu.funkye.clever.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

final class JdbcSecretReencryptionServiceTest {
    private static final String OLD = Base64.getEncoder().encodeToString(bytes(1));
    private static final String NEW = Base64.getEncoder().encodeToString(bytes(33));

    @Test
    void rotatesLegacyAndPreviousKeyEnvelopesAcrossCompositeKeysAndBecomesIdempotent() throws Exception {
        DataSource ds = dataSource("secret-rotation");
        SecretCipher oldCipher = SecretCipher.forTest(OLD);
        SecretCipher rotated = SecretCipher.forTest(NEW, OLD);
        migrateAndInsertPrincipal(ds);
        insertGateway(ds, "gateway-1", oldCipher.encrypt("oauth-old"), legacyV1(OLD, "headers-old"));
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("""
                INSERT INTO clever_oauth_token
                (gateway_id,user_id,issuer,access_token_enc,refresh_token_enc,token_type,expires_at,scopes_json,
                 refresh_lease_id,refresh_lease_until,created_at,updated_at)
                VALUES ('gateway-1','user-1',NULL,?,?, 'Bearer',10000,'[]',NULL,NULL,1,1)
                """)) {
            ps.setString(1, oldCipher.encrypt("access-old"));
            ps.setString(2, rotated.encrypt("refresh-current"));
            ps.executeUpdate();
        }

        JdbcSecretReencryptionService service = new JdbcSecretReencryptionService(ds, rotated);
        assertThat(service.staleSecretCount()).isEqualTo(3);
        assertThat(service.inspect()).filteredOn(value -> value.staleCount() > 0)
                .extracting(value -> value.table() + "." + value.column())
                .containsExactlyInAnyOrder(
                        "clever_gateway.oauth_config_enc",
                        "clever_gateway.add_headers_enc",
                        "clever_oauth_token.access_token_enc");

        JdbcSecretReencryptionService.RotationReport report = service.reencryptBatch(100);
        assertThat(report.staleBefore()).isEqualTo(3);
        assertThat(report.scanned()).isEqualTo(3);
        assertThat(report.reencrypted()).isEqualTo(3);
        assertThat(report.conflicts()).isZero();
        assertThat(report.staleAfter()).isZero();
        assertThat(report.complete()).isTrue();
        assertThat(service.rotationComplete()).isTrue();

        assertEncryptedValue(ds, rotated, "SELECT oauth_config_enc FROM clever_gateway WHERE id='gateway-1'", "oauth-old");
        assertEncryptedValue(ds, rotated, "SELECT add_headers_enc FROM clever_gateway WHERE id='gateway-1'", "headers-old");
        assertEncryptedValue(ds, rotated,
                "SELECT access_token_enc FROM clever_oauth_token WHERE gateway_id='gateway-1' AND user_id='user-1'",
                "access-old");
        assertEncryptedValue(ds, rotated,
                "SELECT refresh_token_enc FROM clever_oauth_token WHERE gateway_id='gateway-1' AND user_id='user-1'",
                "refresh-current");

        JdbcSecretReencryptionService.RotationReport second = service.reencryptBatch(100);
        assertThat(second.staleBefore()).isZero();
        assertThat(second.scanned()).isZero();
        assertThat(second.reencrypted()).isZero();
        assertThat(second.conflicts()).isZero();
        assertThat(second.staleAfter()).isZero();
    }

    @Test
    void undecryptableCiphertextRollsBackTheCurrentColumnBatch() throws Exception {
        DataSource ds = dataSource("secret-rollback");
        SecretCipher oldCipher = SecretCipher.forTest(OLD);
        SecretCipher rotated = SecretCipher.forTest(NEW, OLD);
        migrateAndInsertPrincipal(ds);
        String first = oldCipher.encrypt("first-secret");
        insertGateway(ds, "gateway-a", first, null);
        insertGateway(ds, "gateway-b", "v2:ffffffffffff:not-a-valid-envelope", null);

        JdbcSecretReencryptionService service = new JdbcSecretReencryptionService(ds, rotated);
        assertThatThrownBy(() -> service.reencryptBatch(100))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No configured key can decrypt secret envelope key-id");

        try (Connection c = ds.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT oauth_config_enc FROM clever_gateway WHERE id='gateway-a'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo(first);
            assertThat(rotated.needsReencrypt(rs.getString(1))).isTrue();
        }
    }

    @Test
    void compareAndSwapDoesNotClobberAConcurrentCredentialWrite() throws Exception {
        DataSource ds = dataSource("secret-cas");
        SecretCipher oldCipher = SecretCipher.forTest(OLD);
        SecretCipher rotated = SecretCipher.forTest(NEW, OLD);
        migrateAndInsertPrincipal(ds);
        insertGateway(ds, "gateway-1", oldCipher.encrypt("stale-plaintext"), null);
        AtomicBoolean injected = new AtomicBoolean();

        JdbcSecretReencryptionService service = new JdbcSecretReencryptionService(ds, rotated,
                (table, column, keys) -> {
                    if (!"clever_gateway".equals(table) || !"oauth_config_enc".equals(column)
                            || !List.of("gateway-1").equals(keys) || !injected.compareAndSet(false, true)) return;
                    try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(
                            "UPDATE clever_gateway SET oauth_config_enc=? WHERE id='gateway-1'")) {
                        ps.setString(1, rotated.encrypt("concurrent-plaintext"));
                        assertThat(ps.executeUpdate()).isEqualTo(1);
                    }
                });

        JdbcSecretReencryptionService.RotationReport report = service.reencryptBatch(100);
        assertThat(injected).isTrue();
        assertThat(report.scanned()).isEqualTo(1);
        assertThat(report.reencrypted()).isZero();
        assertThat(report.conflicts()).isEqualTo(1);
        assertThat(report.staleAfter()).isZero();
        assertEncryptedValue(ds, rotated, "SELECT oauth_config_enc FROM clever_gateway WHERE id='gateway-1'",
                "concurrent-plaintext");
    }

    private static void migrateAndInsertPrincipal(DataSource ds) throws Exception {
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) "
                    + "VALUES ('user-1','user-1',NULL,NULL,NULL,TRUE,FALSE,1,1,0)");
        }
    }

    private static void insertGateway(DataSource ds, String id, String oauth, String headers) throws Exception {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("""
                INSERT INTO clever_gateway
                (id,name,url,transport,auth_type,oauth_config_enc,enabled,visibility,team_id,owner_id,add_headers_enc,
                 remove_headers_json,created_at,updated_at,version)
                VALUES (?,?,?,'STREAMABLEHTTP','open',?,TRUE,'private',NULL,'user-1',?,'[]',1,1,0)
                """)) {
            ps.setString(1, id);
            ps.setString(2, id);
            ps.setString(3, "https://" + id + ".example/mcp");
            ps.setString(4, oauth);
            ps.setString(5, headers);
            ps.executeUpdate();
        }
    }

    private static void assertEncryptedValue(DataSource ds, SecretCipher cipher, String sql, String plaintext)
            throws Exception {
        try (Connection c = ds.getConnection(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            String encoded = rs.getString(1);
            assertThat(encoded).startsWith(cipher.currentEnvelopePrefix()).doesNotContain(plaintext);
            assertThat(cipher.decrypt(encoded)).isEqualTo(plaintext);
        }
    }

    private static DataSource dataSource(String name) {
        return new DriverManagerDataSource(
                "jdbc:h2:mem:" + name + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
    }

    private static String legacyV1(String base64Key, String plaintext) throws Exception {
        byte[] key = Base64.getDecoder().decode(base64Key);
        byte[] nonce = new byte[] {0,1,2,3,4,5,6,7,8,9,10,11};
        javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, new javax.crypto.spec.SecretKeySpec(key, "AES"),
                new javax.crypto.spec.GCMParameterSpec(128, nonce));
        byte[] encrypted = cipher.doFinal(plaintext.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        byte[] envelope = new byte[nonce.length + encrypted.length];
        System.arraycopy(nonce, 0, envelope, 0, nonce.length);
        System.arraycopy(encrypted, 0, envelope, nonce.length, encrypted.length);
        return "v1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(envelope);
    }

    private static byte[] bytes(int start) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) out[i] = (byte) (start + i);
        return out;
    }

    private record DriverManagerDataSource(String url) implements DataSource {
        @Override public Connection getConnection() throws SQLException { return DriverManager.getConnection(url); }
        @Override public Connection getConnection(String username, String password) throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }
        @Override public PrintWriter getLogWriter() { return null; }
        @Override public void setLogWriter(PrintWriter out) { }
        @Override public void setLoginTimeout(int seconds) { }
        @Override public int getLoginTimeout() { return 0; }
        @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { return Logger.getGlobal(); }
        @Override public <T> T unwrap(Class<T> iface) throws SQLException { throw new SQLException("not a wrapper"); }
        @Override public boolean isWrapperFor(Class<?> iface) { return false; }
    }
}
''')

print('implemented bounded JDBC secret re-encryption with explicit inventory and CAS safety')
