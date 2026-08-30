from pathlib import Path

ROOT = Path('.')

def write(path: str, content: str) -> None:
    target = ROOT / path
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(content, encoding='utf-8')

write('core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeSession.java', '''package icu.funkye.clever.mcpapps;

/** Short-lived AppBridge security binding. The MCP session id is a host correlation value, not legacy MCP state. */
public record AppBridgeSession(
        String id,
        String principalSubject,
        String mcpSessionId,
        String serverId,
        String resourceUri,
        long createdAt,
        long expiresAt) {
}
''')

write('core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeSessionStore.java', '''package icu.funkye.clever.mcpapps;

import java.util.Optional;

public interface AppBridgeSessionStore {
    AppBridgeSession create(AppBridgeSession session) throws Exception;

    /** Resolve ownership and expiry in the persistence query to avoid a cross-replica check/use race. */
    Optional<AppBridgeSession> findActive(String id, String principalSubject, String mcpSessionId, long now) throws Exception;

    boolean deleteOwned(String id, String principalSubject) throws Exception;
}
''')

write('core/src/main/java/icu/funkye/clever/mcpapps/JdbcAppBridgeSessionStore.java', '''package icu.funkye.clever.mcpapps;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Optional;
import javax.sql.DataSource;

/** Portable JDBC AppBridge session store; intentionally has no in-memory/Redis ownership cache. */
public final class JdbcAppBridgeSessionStore implements AppBridgeSessionStore {
    private final DataSource dataSource;

    public JdbcAppBridgeSessionStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public AppBridgeSession create(AppBridgeSession session) throws Exception {
        String sql = """
                INSERT INTO clever_appbridge_session
                (id,principal_subject,mcp_session_id,server_id,resource_uri,created_at,expires_at)
                VALUES (?,?,?,?,?,?,?)
                """;
        try (var connection = dataSource.getConnection(); PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, session.id());
            ps.setString(2, session.principalSubject());
            ps.setString(3, session.mcpSessionId());
            ps.setString(4, session.serverId());
            ps.setString(5, session.resourceUri());
            ps.setLong(6, session.createdAt());
            ps.setLong(7, session.expiresAt());
            ps.executeUpdate();
            return session;
        }
    }

    @Override
    public Optional<AppBridgeSession> findActive(
            String id, String principalSubject, String mcpSessionId, long now) throws Exception {
        String sql = """
                SELECT id,principal_subject,mcp_session_id,server_id,resource_uri,created_at,expires_at
                FROM clever_appbridge_session
                WHERE id=? AND principal_subject=? AND mcp_session_id=? AND expires_at>?
                """;
        try (var connection = dataSource.getConnection(); PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, principalSubject);
            ps.setString(3, mcpSessionId);
            ps.setLong(4, now);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    @Override
    public boolean deleteOwned(String id, String principalSubject) throws Exception {
        try (var connection = dataSource.getConnection(); PreparedStatement ps = connection.prepareStatement(
                "DELETE FROM clever_appbridge_session WHERE id=? AND principal_subject=?")) {
            ps.setString(1, id);
            ps.setString(2, principalSubject);
            return ps.executeUpdate() == 1;
        }
    }

    private static AppBridgeSession read(ResultSet rs) throws Exception {
        return new AppBridgeSession(
                rs.getString("id"),
                rs.getString("principal_subject"),
                rs.getString("mcp_session_id"),
                rs.getString("server_id"),
                rs.getString("resource_uri"),
                rs.getLong("created_at"),
                rs.getLong("expires_at"));
    }
}
''')

write('core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeSessionService.java', '''package icu.funkye.clever.mcpapps;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;

/** Creates opaque, short-lived bridge sessions and delegates all ownership checks to JDBC. */
public final class AppBridgeSessionService {
    private static final int TOKEN_BYTES = 32;
    private static final int MAX_BINDING_LENGTH = 2048;
    private static final Duration MAX_TTL = Duration.ofMinutes(30);

    private final McpAppsPolicy policy;
    private final AppBridgeSessionStore store;
    private final Duration ttl;
    private final SecureRandom random;

    public AppBridgeSessionService(McpAppsPolicy policy, AppBridgeSessionStore store, Duration ttl) {
        this(policy, store, ttl, new SecureRandom());
    }

    AppBridgeSessionService(McpAppsPolicy policy, AppBridgeSessionStore store, Duration ttl, SecureRandom random) {
        this.policy = policy;
        this.store = store;
        this.ttl = requireTtl(ttl);
        this.random = random;
    }

    public AppBridgeSession create(
            String principalSubject, String mcpSessionId, String serverId, String resourceUri, long now) throws Exception {
        requireEnabled();
        String subject = requireBinding(principalSubject, "principal subject");
        String hostSession = requireBinding(mcpSessionId, "Mcp-Session-Id");
        String server = requireBinding(serverId, "server id");
        String resource = requireBinding(resourceUri, "resource URI");
        if (!resource.regionMatches(true, 0, "ui://", 0, 5)) {
            throw new IllegalArgumentException("AppBridge resource URI must use ui://");
        }
        long ttlMillis = ttl.toMillis();
        long expiresAt;
        try { expiresAt = Math.addExact(now, ttlMillis); }
        catch (ArithmeticException e) { throw new IllegalArgumentException("AppBridge session expiry overflow", e); }
        return store.create(new AppBridgeSession(randomId(), subject, hostSession, server, resource, now, expiresAt));
    }

    public Optional<AppBridgeSession> resolve(
            String id, String principalSubject, String mcpSessionId, long now) throws Exception {
        requireEnabled();
        return store.findActive(requireBinding(id, "bridge session id"),
                requireBinding(principalSubject, "principal subject"),
                requireBinding(mcpSessionId, "Mcp-Session-Id"), now);
    }

    private String randomId() {
        byte[] bytes = new byte[TOKEN_BYTES];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private void requireEnabled() {
        if (!policy.enabled()) throw new IllegalArgumentException("MCP Apps support is disabled");
    }

    private static Duration requireTtl(Duration value) {
        if (value == null || value.isZero() || value.isNegative() || value.compareTo(MAX_TTL) > 0) {
            throw new IllegalArgumentException("AppBridge session TTL must be > 0 and <= 30 minutes");
        }
        return value;
    }

    private static String requireBinding(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " must not be blank");
        String normalized = value.trim();
        if (normalized.length() > MAX_BINDING_LENGTH) throw new IllegalArgumentException(field + " is too long");
        return normalized;
    }
}
''')

write('core/src/test/java/icu/funkye/clever/mcpapps/JdbcAppBridgeSessionStoreTest.java', '''package icu.funkye.clever.mcpapps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.persistence.DatabaseDialect;
import icu.funkye.clever.persistence.DatabaseDialectResolver;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import java.sql.Connection;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class JdbcAppBridgeSessionStoreTest {
    private HikariDataSource dataSource;
    private JdbcAppBridgeSessionStore store;

    @BeforeEach
    void setUp() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:appbridge;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(2);
        dataSource = new HikariDataSource(config);
        try (Connection connection = dataSource.getConnection()) {
            DatabaseDialect dialect = DatabaseDialectResolver.resolve(connection, "auto");
            new JdbcSchemaMigrator(dataSource, dialect).migrate();
        }
        store = new JdbcAppBridgeSessionStore(dataSource);
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) dataSource.close();
    }

    @Test
    void ownershipHostBindingAndExpiryAreCheckedInsideTheLookup() throws Exception {
        store.create(new AppBridgeSession(
                "bridge-1", "user-1", "host-session-1", "server-1", "ui://widgets/search", 100, 200));

        assertThat(store.findActive("bridge-1", "user-1", "host-session-1", 150)).isPresent();
        assertThat(store.findActive("bridge-1", "user-2", "host-session-1", 150)).isEmpty();
        assertThat(store.findActive("bridge-1", "user-1", "host-session-2", 150)).isEmpty();
        assertThat(store.findActive("bridge-1", "user-1", "host-session-1", 200)).isEmpty();
        assertThat(store.deleteOwned("bridge-1", "user-2")).isFalse();
        assertThat(store.deleteOwned("bridge-1", "user-1")).isTrue();
    }

    @Test
    void serviceIsDisabledByDefaultAndCreatesOpaqueBoundSessionsOnlyWhenEnabled() throws Exception {
        AppBridgeSessionService disabled = new AppBridgeSessionService(
                new McpAppsPolicy(false), store, Duration.ofMinutes(5));
        assertThatThrownBy(() -> disabled.create("user-1", "host-1", "server-1", "ui://widgets/search", 100))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("disabled");

        AppBridgeSessionService enabled = new AppBridgeSessionService(
                new McpAppsPolicy(true), store, Duration.ofMinutes(5));
        AppBridgeSession session = enabled.create("user-1", "host-1", "server-1", "ui://widgets/search", 1_000);
        assertThat(session.id()).hasSize(43).doesNotContain("user-1", "host-1");
        assertThat(session.expiresAt()).isEqualTo(301_000);
        assertThat(enabled.resolve(session.id(), "user-1", "host-1", 2_000)).contains(session);
        assertThat(enabled.resolve(session.id(), "other", "host-1", 2_000)).isEmpty();
    }
}
''')

migrator = ROOT / 'core/src/main/java/icu/funkye/clever/persistence/JdbcSchemaMigrator.java'
text = migrator.read_text(encoding='utf-8')
old = '''                        new JdbcMigration(7, "provider-neutral task routing",\n                                JdbcSchemaMigrator.this::createProviderTaskBindingTable));'''
new = '''                        new JdbcMigration(7, "provider-neutral task routing",\n                                JdbcSchemaMigrator.this::createProviderTaskBindingTable),\n                        new JdbcMigration(8, "durable MCP Apps AppBridge sessions",\n                                JdbcSchemaMigrator.this::createAppBridgeSessionTable));'''
if old not in text:
    raise SystemExit('migration list anchor missing')
text = text.replace(old, new, 1)
anchor = '''    private void createTables(Connection connection) throws SQLException {\n        for (String sql : tableDdls()) execute(connection, sql);\n    }\n'''
method = '''    private void createAppBridgeSessionTable(Connection connection) throws SQLException {\n        execute(connection, """\n                CREATE TABLE IF NOT EXISTS clever_appbridge_session (\n                  id VARCHAR(64) PRIMARY KEY,\n                  principal_subject VARCHAR(512) NOT NULL,\n                  mcp_session_id VARCHAR(512) NOT NULL,\n                  server_id VARCHAR(36) NOT NULL,\n                  resource_uri VARCHAR(2048) NOT NULL,\n                  created_at BIGINT NOT NULL,\n                  expires_at BIGINT NOT NULL\n                )\n                """);\n    }\n\n'''
if anchor not in text:
    raise SystemExit('createTables anchor missing')
text = text.replace(anchor, method + anchor, 1)
migrator.write_text(text, encoding='utf-8')
