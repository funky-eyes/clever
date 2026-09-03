package icu.funkye.clever.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditQuery;
import icu.funkye.clever.audit.AuditRecord;
import icu.funkye.clever.audit.AuditRecordFingerprint;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.List;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class DataPlaneAuditJdbcModuleTest {
    @Test
    void legacyAuditFingerprintSurvivesAgentProjectionUpgrade() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:data-plane-audit-legacy;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.POSTGRESQL, List.of()).migrate();
        AuditRecord legacy = new AuditRecord(
                "audit-1", 1234L, "corr-1", AuditAction.EXECUTE,
                "tool", "tool-1", "demo", "user-1", "user@example.com", "team-a",
                "127.0.0.1", "test-agent", "/mcp", "POST", "session",
                "restricted", false, true, null,
                "{\"mcp_method\":\"tools/call\"}");
        String originalFingerprint = AuditRecordFingerprint.sha256(legacy);

        try (Connection connection = ds.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                    INSERT INTO clever_audit_trail(
                      id,timestamp,correlation_id,action,resource_type,resource_id,resource_name,
                      user_id,user_email,team_id,client_ip,user_agent,request_path,request_method,
                      auth_method,data_classification,requires_review,success,error_message,context_json)
                    VALUES (
                      'audit-1',1234,'corr-1','EXECUTE','tool','tool-1','demo',
                      'user-1','user@example.com','team-a','127.0.0.1','test-agent','/mcp','POST',
                      'session','restricted',FALSE,TRUE,NULL,'{\"mcp_method\":\"tools/call\"}')
                    """);
        }

        JdbcSchemaMigrator upgrade = new JdbcSchemaMigrator(
                ds, StandardDatabaseDialect.POSTGRESQL, List.of(new DataPlaneAuditJdbcModule()));
        upgrade.migrate();
        upgrade.migrate();

        AuditRecord upgraded = new JdbcAuditTrailStore(ds).get("audit-1").orElseThrow();
        assertThat(upgraded.agentId()).isNull();
        assertThat(upgraded.agentName()).isNull();
        assertThat(AuditRecordFingerprint.sha256(upgraded)).isEqualTo(originalFingerprint);
    }

    @Test
    void agentProjectionIsSearchableWithoutChangingCanonicalContext() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:data-plane-audit-search;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL,
                List.of(new DataPlaneAuditJdbcModule())).migrate();
        JdbcAuditTrailStore store = new JdbcAuditTrailStore(ds);
        store.append(record("audit-a", "agent-a", "finance-agent"));
        store.append(record("audit-b", "agent-b", "hr-agent"));

        List<AuditRecord> result = store.search(new AuditQuery(
                null, "agent-a", null, null, null, null, null, null, 100, 0));

        assertThat(result).extracting(AuditRecord::id).containsExactly("audit-a");
        assertThat(result.getFirst().agentName()).isEqualTo("finance-agent");
        assertThat(result.getFirst().contextJson()).contains("\"agent_id\":\"agent-a\"");
    }

    private static AuditRecord record(String id, String agentId, String agentName) {
        return new AuditRecord(id, 2000L, "corr-" + id, AuditAction.EXECUTE,
                "tool", null, "demo", "user-1", "user@example.com", agentId, agentName,
                "team-a", "127.0.0.1", "test", "/mcp", "POST", "session",
                "restricted", false, true, null,
                "{\"mcp_method\":\"tools/call\",\"agent_id\":\"" + agentId
                        + "\",\"agent_name\":\"" + agentName + "\",\"identity_mode\":\"dual\"}");
    }

    private record DriverManagerDataSource(String url) implements DataSource {
        @Override public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, "sa", "");
        }
        @Override public Connection getConnection(String username, String password) throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }
        @Override public PrintWriter getLogWriter() { return DriverManager.getLogWriter(); }
        @Override public void setLogWriter(PrintWriter out) { DriverManager.setLogWriter(out); }
        @Override public void setLoginTimeout(int seconds) { DriverManager.setLoginTimeout(seconds); }
        @Override public int getLoginTimeout() { return DriverManager.getLoginTimeout(); }
        @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }
        @Override public <T> T unwrap(Class<T> iface) throws SQLException { throw new SQLException("not a wrapper"); }
        @Override public boolean isWrapperFor(Class<?> iface) { return false; }
    }
}
