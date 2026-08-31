from pathlib import Path

BASE = "ede6927701ebae9c988e56d43b18f70aa0be2ccd"


def write(path, content):
    p = Path(path)
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(content, encoding="utf-8")


def replace_once(path, old, new):
    p = Path(path)
    text = p.read_text(encoding="utf-8")
    count = text.count(old)
    if count != 1:
        raise SystemExit(f"expected one anchor in {path}, found {count}: {old[:120]!r}")
    p.write_text(text.replace(old, new, 1), encoding="utf-8")


write("core/src/main/java/icu/funkye/clever/auth/SessionTokenRecord.java", r'''package icu.funkye.clever.auth;

/** Authoritative server-side catalog entry for an interactive session JWT. Times are epoch seconds. */
public record SessionTokenRecord(
        String jti,
        String userId,
        long issuedAt,
        long expiresAt,
        long revokedAt) {

    public SessionTokenRecord {
        if (jti == null || jti.isBlank()) throw new IllegalArgumentException("session jti is required");
        if (userId == null || userId.isBlank()) throw new IllegalArgumentException("session userId is required");
        if (issuedAt < 0 || expiresAt <= issuedAt) throw new IllegalArgumentException("invalid session lifetime");
        if (revokedAt < 0) throw new IllegalArgumentException("revokedAt must be non-negative");
    }

    public boolean revoked() { return revokedAt > 0; }
}
''')

write("core/src/main/java/icu/funkye/clever/auth/SessionTokenStore.java", r'''package icu.funkye.clever.auth;

import java.util.Optional;

/** Durable session JTI catalog. Implementations must be safe across multiple Clever replicas. */
public interface SessionTokenStore {
    void create(SessionTokenRecord record) throws Exception;
    Optional<SessionTokenRecord> find(String jti) throws Exception;
    boolean revoke(String jti, String userId, long revokedAt) throws Exception;
    int revokeAllForUser(String userId, long revokedAt) throws Exception;
    int deleteExpiredBefore(long nowEpochSeconds, int limit) throws Exception;
}
''')

write("core/src/main/java/icu/funkye/clever/auth/SessionTokenService.java", r'''package icu.funkye.clever.auth;

import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Authoritative session issuance, validation, and revocation over the durable JTI catalog. */
public final class SessionTokenService {
    private static final Logger LOG = LoggerFactory.getLogger(SessionTokenService.class);
    private static final int PRUNE_BATCH = 256;

    private final SessionTokenStore store;
    private final LongSupplier epochSeconds;

    public SessionTokenService(SessionTokenStore store) {
        this(store, () -> Instant.now().getEpochSecond());
    }

    SessionTokenService(SessionTokenStore store, LongSupplier epochSeconds) {
        this.store = Objects.requireNonNull(store, "store");
        this.epochSeconds = Objects.requireNonNull(epochSeconds, "epochSeconds");
    }

    /** Sign first, persist the exact signed JTI, and return the JWT only after the catalog write commits. */
    public IssuedSession issue(LocalJwtService jwt, String subject, Set<String> narrowedTeams,
                               long issuedAt, long expiresAt) throws Exception {
        String token = jwt.issueSessionToken(subject, narrowedTeams, issuedAt, expiresAt);
        LocalJwtService.TokenClaims claims = jwt.verify(token);
        if (!"session".equals(claims.tokenUse()) || !subject.equals(claims.subject())
                || claims.issuedAt() != issuedAt || claims.expiresAt() != expiresAt) {
            throw new IllegalStateException("locally issued session JWT did not round-trip exactly");
        }
        SessionTokenRecord record = new SessionTokenRecord(
                claims.jti(), claims.subject(), claims.issuedAt(), claims.expiresAt(), 0);
        store.create(record);
        try {
            store.deleteExpiredBefore(epochSeconds.getAsLong(), PRUNE_BATCH);
        } catch (Exception e) {
            // Cleanup is bounded housekeeping; it must never turn a committed fresh session into a failed login.
            LOG.warn("Session-token expiry cleanup failed after issuance; causeType={}", e.getClass().getName());
        }
        return new IssuedSession(token, record);
    }

    public SessionTokenRecord requireActive(LocalJwtService.TokenClaims claims)
            throws AuthenticationException, Exception {
        if (claims == null || !"session".equals(claims.tokenUse())) {
            throw new AuthenticationException("Session bearer token required");
        }
        SessionTokenRecord record = store.find(claims.jti())
                .orElseThrow(() -> new AuthenticationException("Unknown session"));
        long now = epochSeconds.getAsLong();
        if (record.revoked() || record.expiresAt() <= now) {
            throw new AuthenticationException("Session revoked or expired");
        }
        if (!record.userId().equals(claims.subject())
                || record.issuedAt() != claims.issuedAt()
                || record.expiresAt() != claims.expiresAt()) {
            throw new AuthenticationException("Session claims do not match the authoritative catalog");
        }
        return record;
    }

    public void revokeActive(LocalJwtService.TokenClaims claims) throws AuthenticationException, Exception {
        SessionTokenRecord record = requireActive(claims);
        long now = epochSeconds.getAsLong();
        if (!store.revoke(record.jti(), record.userId(), now)) {
            throw new AuthenticationException("Session already revoked");
        }
    }

    /** Foundation for password reset / account-security workflows. */
    public int revokeAllForUser(String userId) throws Exception {
        if (userId == null || userId.isBlank()) throw new IllegalArgumentException("userId is required");
        return store.revokeAllForUser(userId, epochSeconds.getAsLong());
    }

    public record IssuedSession(String token, SessionTokenRecord record) {
        public IssuedSession {
            Objects.requireNonNull(token, "token");
            Objects.requireNonNull(record, "record");
        }
    }
}
''')

write("core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcSessionTokenStore.java", r'''package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.SessionTokenRecord;
import icu.funkye.clever.auth.SessionTokenStore;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Optional;
import javax.sql.DataSource;

/** JDBC authoritative session JTI catalog. No raw bearer token is ever persisted. */
public final class JdbcSessionTokenStore implements SessionTokenStore {
    private final DataSource dataSource;

    public JdbcSessionTokenStore(DataSource dataSource) {
        if (dataSource == null) throw new IllegalArgumentException("dataSource is required");
        this.dataSource = dataSource;
    }

    @Override
    public void create(SessionTokenRecord record) throws Exception {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     INSERT INTO clever_session_token(jti,user_id,issued_at,expires_at,revoked_at,created_at)
                     VALUES (?,?,?,?,?,?)
                     """)) {
            statement.setString(1, record.jti());
            statement.setString(2, record.userId());
            statement.setLong(3, record.issuedAt());
            statement.setLong(4, record.expiresAt());
            statement.setLong(5, record.revokedAt());
            statement.setLong(6, record.issuedAt());
            if (statement.executeUpdate() != 1) throw new IllegalStateException("session token insert did not affect one row");
        }
    }

    @Override
    public Optional<SessionTokenRecord> find(String jti) throws Exception {
        if (jti == null || jti.isBlank()) return Optional.empty();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT jti,user_id,issued_at,expires_at,revoked_at
                     FROM clever_session_token WHERE jti=?
                     """)) {
            statement.setString(1, jti);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                return Optional.of(read(rs));
            }
        }
    }

    @Override
    public boolean revoke(String jti, String userId, long revokedAt) throws Exception {
        if (jti == null || jti.isBlank() || userId == null || userId.isBlank()) return false;
        if (revokedAt <= 0) throw new IllegalArgumentException("revokedAt must be positive");
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     UPDATE clever_session_token SET revoked_at=?
                     WHERE jti=? AND user_id=? AND revoked_at=0
                     """)) {
            statement.setLong(1, revokedAt);
            statement.setString(2, jti);
            statement.setString(3, userId);
            return statement.executeUpdate() == 1;
        }
    }

    @Override
    public int revokeAllForUser(String userId, long revokedAt) throws Exception {
        if (userId == null || userId.isBlank()) throw new IllegalArgumentException("userId is required");
        if (revokedAt <= 0) throw new IllegalArgumentException("revokedAt must be positive");
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     UPDATE clever_session_token SET revoked_at=? WHERE user_id=? AND revoked_at=0
                     """)) {
            statement.setLong(1, revokedAt);
            statement.setString(2, userId);
            return statement.executeUpdate();
        }
    }

    @Override
    public int deleteExpiredBefore(long nowEpochSeconds, int limit) throws Exception {
        if (nowEpochSeconds < 0) throw new IllegalArgumentException("nowEpochSeconds must be non-negative");
        if (limit < 1 || limit > 10_000) throw new IllegalArgumentException("limit must be between 1 and 10000");
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                ArrayList<String> ids = new ArrayList<>();
                try (PreparedStatement select = connection.prepareStatement("""
                        SELECT jti FROM clever_session_token
                        WHERE expires_at<=? ORDER BY expires_at,jti LIMIT ?
                        """)) {
                    select.setLong(1, nowEpochSeconds);
                    select.setInt(2, limit);
                    try (ResultSet rs = select.executeQuery()) {
                        while (rs.next()) ids.add(rs.getString(1));
                    }
                }
                int deleted = 0;
                try (PreparedStatement delete = connection.prepareStatement(
                        "DELETE FROM clever_session_token WHERE jti=? AND expires_at<=?")) {
                    for (String jti : ids) {
                        delete.setString(1, jti);
                        delete.setLong(2, nowEpochSeconds);
                        delete.addBatch();
                    }
                    for (int count : delete.executeBatch()) if (count > 0) deleted += count;
                }
                connection.commit();
                return deleted;
            } catch (Exception e) {
                try { connection.rollback(); } catch (Exception ignored) { }
                throw e;
            }
        }
    }

    private static SessionTokenRecord read(ResultSet rs) throws Exception {
        return new SessionTokenRecord(rs.getString("jti"), rs.getString("user_id"),
                rs.getLong("issued_at"), rs.getLong("expires_at"), rs.getLong("revoked_at"));
    }
}
''')

# Extend auth JDBC module with migration v2 and store registration.
replace_once(
    "core/src/main/java/icu/funkye/clever/persistence/AuthJdbcModule.java",
    'import icu.funkye.clever.auth.LoginProtectionStore;\nimport icu.funkye.clever.persistence.jdbc.JdbcLoginProtectionStore;\n',
    'import icu.funkye.clever.auth.LoginProtectionStore;\n'
    'import icu.funkye.clever.auth.SessionTokenStore;\n'
    'import icu.funkye.clever.persistence.jdbc.JdbcLoginProtectionStore;\n'
    'import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;\n'
)
replace_once(
    "core/src/main/java/icu/funkye/clever/persistence/AuthJdbcModule.java",
    '        stores.add(LoginProtectionStore.class, new JdbcLoginProtectionStore(context.dataSource()));\n',
    '        stores.add(LoginProtectionStore.class, new JdbcLoginProtectionStore(context.dataSource()));\n'
    '        stores.add(SessionTokenStore.class, new JdbcSessionTokenStore(context.dataSource()));\n'
)
replace_once(
    "core/src/main/java/icu/funkye/clever/persistence/AuthJdbcModule.java",
    '        return List.of(new JdbcMigration(1, "Durable interactive login failure lockout", AuthJdbcModule::createTables));\n',
    '        return List.of(\n'
    '                new JdbcMigration(1, "Durable interactive login failure lockout", AuthJdbcModule::createTables),\n'
    '                new JdbcMigration(2, "Authoritative interactive session JTI catalog", AuthJdbcModule::createSessionTables));\n'
)
replace_once(
    "core/src/main/java/icu/funkye/clever/persistence/AuthJdbcModule.java",
    '''    private static void createTables(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS clever_login_failure (
                      user_id VARCHAR(36) PRIMARY KEY,
                      failed_count INTEGER NOT NULL,
                      locked_until BIGINT NOT NULL,
                      updated_at BIGINT NOT NULL,
                      FOREIGN KEY(user_id) REFERENCES clever_user(id) ON DELETE CASCADE
                    )
                    """);
        }
    }
''',
    '''    private static void createTables(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS clever_login_failure (
                      user_id VARCHAR(36) PRIMARY KEY,
                      failed_count INTEGER NOT NULL,
                      locked_until BIGINT NOT NULL,
                      updated_at BIGINT NOT NULL,
                      FOREIGN KEY(user_id) REFERENCES clever_user(id) ON DELETE CASCADE
                    )
                    """);
        }
    }

    private static void createSessionTables(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE clever_session_token (
                      jti VARCHAR(64) PRIMARY KEY,
                      user_id VARCHAR(36) NOT NULL,
                      issued_at BIGINT NOT NULL,
                      expires_at BIGINT NOT NULL,
                      revoked_at BIGINT NOT NULL,
                      created_at BIGINT NOT NULL,
                      FOREIGN KEY(user_id) REFERENCES clever_user(id) ON DELETE CASCADE
                    )
                    """);
            statement.execute("CREATE INDEX idx_clever_session_token_user ON clever_session_token(user_id)");
            statement.execute("CREATE INDEX idx_clever_session_token_expiry ON clever_session_token(expires_at)");
        }
    }
'''
)

# AuthService: session catalog becomes authoritative before resolving current JDBC identity/roles/teams.
replace_once(
    "core/src/main/java/icu/funkye/clever/auth/AuthService.java",
    '    private final IdentityStore identities;\n',
    '    private final IdentityStore identities;\n    private final SessionTokenService sessions;\n'
)
replace_once(
    "core/src/main/java/icu/funkye/clever/auth/AuthService.java",
    '''    public AuthService(CleverConfig config, LocalJwtService jwt, ApiTokenStore tokenStore, IdentityStore identities) {
        this.bootstrapToken = config.managementBootstrapToken();
        this.jwt = jwt;
        this.tokenStore = tokenStore;
        this.identities = identities;
        this.oidc = new OidcAuthenticator(config);
        this.oidcJitProvisioning = config.oidcJitProvisioning();
    }
''',
    '''    public AuthService(CleverConfig config, LocalJwtService jwt, ApiTokenStore tokenStore, IdentityStore identities,
                       SessionTokenService sessions) {
        this.bootstrapToken = config.managementBootstrapToken();
        this.jwt = jwt;
        this.tokenStore = tokenStore;
        this.identities = identities;
        this.sessions = java.util.Objects.requireNonNull(sessions, "sessions");
        this.oidc = new OidcAuthenticator(config);
        this.oidcJitProvisioning = config.oidcJitProvisioning();
    }
'''
)
replace_once(
    "core/src/main/java/icu/funkye/clever/auth/AuthService.java",
    '''        if ("session".equals(claims.tokenUse())) {
            try {
                return identities.resolveSessionPrincipal(
                        claims.subject(), claims.teams(), claims.teamsClaimPresent());
            } catch (AuthenticationException e) {
                throw e;
            } catch (Exception e) {
                throw new AuthenticationException("Session identity store unavailable");
            }
        }
''',
    '''        if ("session".equals(claims.tokenUse())) {
            try {
                // Fail closed for legacy/unregistered JTI values before consulting identity authorization state.
                sessions.requireActive(claims);
                return identities.resolveSessionPrincipal(
                        claims.subject(), claims.teams(), claims.teamsClaimPresent());
            } catch (AuthenticationException e) {
                throw e;
            } catch (Exception e) {
                throw new AuthenticationException("Session catalog or identity store unavailable");
            }
        }
'''
)

# AuthApi: login publishes token only after durable JTI insert; logout revokes exact active session.
replace_once(
    "core/src/main/java/icu/funkye/clever/auth/AuthApi.java",
    '    private final LoginProtectionSettings loginSettings;\n',
    '    private final LoginProtectionSettings loginSettings;\n    private final SessionTokenService sessions;\n'
)
replace_once(
    "core/src/main/java/icu/funkye/clever/auth/AuthApi.java",
    '''    public AuthApi(IdentityStore identities, LocalJwtService jwt, CleverConfig config,
                   LoginProtectionStore loginProtection, LoginProtectionSettings loginSettings) {
        this(identities, jwt, config.sessionTtl().toSeconds(), loginProtection, loginSettings,
                System::currentTimeMillis, System::nanoTime, LockSupport::parkNanos);
    }

    AuthApi(IdentityStore identities, LocalJwtService jwt, long sessionTtlSeconds,
            LoginProtectionStore loginProtection, LoginProtectionSettings loginSettings,
            LongSupplier epochMillis, LongSupplier nanoTime, LongConsumer parkNanos) {
''',
    '''    public AuthApi(IdentityStore identities, LocalJwtService jwt, CleverConfig config,
                   LoginProtectionStore loginProtection, LoginProtectionSettings loginSettings,
                   SessionTokenService sessions) {
        this(identities, jwt, config.sessionTtl().toSeconds(), loginProtection, loginSettings, sessions,
                System::currentTimeMillis, System::nanoTime, LockSupport::parkNanos);
    }

    AuthApi(IdentityStore identities, LocalJwtService jwt, long sessionTtlSeconds,
            LoginProtectionStore loginProtection, LoginProtectionSettings loginSettings,
            SessionTokenService sessions, LongSupplier epochMillis, LongSupplier nanoTime, LongConsumer parkNanos) {
'''
)
replace_once(
    "core/src/main/java/icu/funkye/clever/auth/AuthApi.java",
    '        this.loginSettings = java.util.Objects.requireNonNull(loginSettings, "loginSettings");\n',
    '        this.loginSettings = java.util.Objects.requireNonNull(loginSettings, "loginSettings");\n'
    '        this.sessions = java.util.Objects.requireNonNull(sessions, "sessions");\n'
)
replace_once(
    "core/src/main/java/icu/funkye/clever/auth/AuthApi.java",
    '        router.post("/auth/login", this::login);\n',
    '        router.post("/auth/login", this::login);\n        router.post("/auth/logout", this::logout);\n'
)
replace_once(
    "core/src/main/java/icu/funkye/clever/auth/AuthApi.java",
    '''            String accessToken = jwt.issueSessionToken(user.id(), null, nowSeconds, expires);
            ObjectNode body = JSON.createObjectNode();
            body.put("access_token", accessToken);
''',
    '''            SessionTokenService.IssuedSession issued = sessions.issue(jwt, user.id(), null, nowSeconds, expires);
            ObjectNode body = JSON.createObjectNode();
            body.put("access_token", issued.token());
'''
)
replace_once(
    "core/src/main/java/icu/funkye/clever/auth/AuthApi.java",
    '''    private GatewayResponse invalidCredentials(long startedNanos) {
''',
    '''    GatewayResponse logout(GatewayRequest request) {
        try {
            String authorization = request.header("authorization");
            if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
                return unauthorized("Invalid session");
            }
            String raw = authorization.substring(7).trim();
            if (raw.isEmpty()) return unauthorized("Invalid session");
            LocalJwtService.TokenClaims claims = jwt.verify(raw);
            if (!"session".equals(claims.tokenUse())) return unauthorized("Invalid session");
            sessions.revokeActive(claims);
            return new GatewayResponse(204, Map.of(
                    "cache-control", "no-store",
                    "pragma", "no-cache"), new byte[0]);
        } catch (AuthenticationException e) {
            return unauthorized("Invalid session");
        } catch (Exception e) {
            return error(500, "Authentication service unavailable");
        }
    }

    private GatewayResponse invalidCredentials(long startedNanos) {
'''
)

# Application wiring.
replace_once(
    "core/src/main/java/icu/funkye/clever/CleverApplication.java",
    'import icu.funkye.clever.auth.LoginProtectionStore;\n',
    'import icu.funkye.clever.auth.LoginProtectionStore;\n'
    'import icu.funkye.clever.auth.SessionTokenService;\n'
    'import icu.funkye.clever.auth.SessionTokenStore;\n'
)
replace_once(
    "core/src/main/java/icu/funkye/clever/CleverApplication.java",
    '''        LoginProtectionStore loginProtection = stores.require(LoginProtectionStore.class);
        LoginProtectionSettings loginProtectionSettings = LoginProtectionSettings.fromSystem();
''',
    '''        LoginProtectionStore loginProtection = stores.require(LoginProtectionStore.class);
        LoginProtectionSettings loginProtectionSettings = LoginProtectionSettings.fromSystem();
        SessionTokenService sessions = new SessionTokenService(stores.require(SessionTokenStore.class));
'''
)
replace_once(
    "core/src/main/java/icu/funkye/clever/CleverApplication.java",
    '        AuthService auth = new AuthService(config, jwt, tokenStore, identities);\n',
    '        AuthService auth = new AuthService(config, jwt, tokenStore, identities, sessions);\n'
)
replace_once(
    "core/src/main/java/icu/funkye/clever/CleverApplication.java",
    '        new AuthApi(identities, jwt, config, loginProtection, loginProtectionSettings).register(router);\n',
    '        new AuthApi(identities, jwt, config, loginProtection, loginProtectionSettings, sessions).register(router);\n'
)

# Existing login tests use an in-memory authoritative session store.
TEST = "core/src/test/java/icu/funkye/clever/auth/AuthApiLoginProtectionTest.java"
replace_once(
    TEST,
    '''        AuthApi api = new AuthApi(identity(user), new LocalJwtService(Optional.of(JWT_SECRET)), 3600,
                protection, new LoginProtectionSettings(10, Duration.ofSeconds(60), Duration.ZERO),
                epoch, nanos::get, ignored -> { });
''',
    '''        AuthApi api = new AuthApi(identity(user), new LocalJwtService(Optional.of(JWT_SECRET)), 3600,
                protection, new LoginProtectionSettings(10, Duration.ofSeconds(60), Duration.ZERO),
                sessionService(), epoch, nanos::get, ignored -> { });
'''
)
replace_once(
    TEST,
    '''        return new AuthApi(identities, new LocalJwtService(Optional.of(JWT_SECRET)), 3600,
                protection, settings, now::get, nanos::get, park);
''',
    '''        return new AuthApi(identities, new LocalJwtService(Optional.of(JWT_SECRET)), 3600,
                protection, settings, sessionService(), now::get, nanos::get, park);
'''
)
replace_once(
    TEST,
    '''    private static IdentityStore identity(UserRecord user) {
''',
    '''    private static SessionTokenService sessionService() {
        return new SessionTokenService(new InMemorySessionTokenStore(), () -> 1_800_000_000L);
    }

    private static IdentityStore identity(UserRecord user) {
'''
)
replace_once(
    TEST,
    '''    private static final class InMemoryLoginProtectionStore implements LoginProtectionStore {
''',
    '''    private static final class InMemorySessionTokenStore implements SessionTokenStore {
        private final java.util.Map<String, SessionTokenRecord> records = new java.util.HashMap<>();
        @Override public synchronized void create(SessionTokenRecord record) { records.put(record.jti(), record); }
        @Override public synchronized Optional<SessionTokenRecord> find(String jti) { return Optional.ofNullable(records.get(jti)); }
        @Override public synchronized boolean revoke(String jti, String userId, long revokedAt) {
            SessionTokenRecord current = records.get(jti);
            if (current == null || current.revoked() || !current.userId().equals(userId)) return false;
            records.put(jti, new SessionTokenRecord(jti, userId, current.issuedAt(), current.expiresAt(), revokedAt));
            return true;
        }
        @Override public int revokeAllForUser(String userId, long revokedAt) { return 0; }
        @Override public int deleteExpiredBefore(long nowEpochSeconds, int limit) { return 0; }
    }

    private static final class InMemoryLoginProtectionStore implements LoginProtectionStore {
'''
)

write("core/src/test/java/icu/funkye/clever/auth/SessionTokenServiceTest.java", r'''package icu.funkye.clever.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class SessionTokenServiceTest {
    private static final String JWT_SECRET = "session-catalog-test-secret-session-catalog-123";

    @Test
    void issuedSessionIsCatalogedAndValidatesExactClaims() throws Exception {
        MemoryStore store = new MemoryStore();
        AtomicLong now = new AtomicLong(1_800_000_000L);
        SessionTokenService service = new SessionTokenService(store, now::get);
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));

        SessionTokenService.IssuedSession issued = service.issue(jwt, "user-1", Set.of("team-a"),
                now.get(), now.get() + 3600);
        LocalJwtService.TokenClaims claims = jwt.verify(issued.token());
        assertThat(store.find(claims.jti())).contains(issued.record());
        assertThat(service.requireActive(claims)).isEqualTo(issued.record());
    }

    @Test
    void missingRevokedExpiredAndMismatchedCatalogEntriesFailClosed() throws Exception {
        MemoryStore store = new MemoryStore();
        AtomicLong now = new AtomicLong(10_000L);
        SessionTokenService service = new SessionTokenService(store, now::get);
        LocalJwtService.TokenClaims claims = new LocalJwtService.TokenClaims(
                "user-1", "jti-1", "session", Set.of(), Set.of(), false, false, 9_000, 11_000);

        assertThatThrownBy(() -> service.requireActive(claims)).isInstanceOf(AuthenticationException.class);
        store.create(new SessionTokenRecord("jti-1", "other-user", 9_000, 11_000, 0));
        assertThatThrownBy(() -> service.requireActive(claims)).isInstanceOf(AuthenticationException.class);
        store.records.put("jti-1", new SessionTokenRecord("jti-1", "user-1", 9_000, 11_000, 9_999));
        assertThatThrownBy(() -> service.requireActive(claims)).isInstanceOf(AuthenticationException.class);
        store.records.put("jti-1", new SessionTokenRecord("jti-1", "user-1", 9_000, 11_000, 0));
        now.set(11_000);
        assertThatThrownBy(() -> service.requireActive(claims)).isInstanceOf(AuthenticationException.class);
    }

    @Test
    void revokeAllProvidesPasswordResetFoundation() throws Exception {
        MemoryStore store = new MemoryStore();
        AtomicLong now = new AtomicLong(20_000L);
        SessionTokenService service = new SessionTokenService(store, now::get);
        store.create(new SessionTokenRecord("one", "user-1", 19_000, 21_000, 0));
        store.create(new SessionTokenRecord("two", "user-1", 19_000, 21_000, 0));
        store.create(new SessionTokenRecord("three", "user-2", 19_000, 21_000, 0));
        assertThat(service.revokeAllForUser("user-1")).isEqualTo(2);
        assertThat(store.records.get("one").revokedAt()).isEqualTo(20_000L);
        assertThat(store.records.get("two").revokedAt()).isEqualTo(20_000L);
        assertThat(store.records.get("three").revoked()).isFalse();
    }

    private static final class MemoryStore implements SessionTokenStore {
        private final Map<String, SessionTokenRecord> records = new HashMap<>();
        @Override public synchronized void create(SessionTokenRecord record) { records.put(record.jti(), record); }
        @Override public synchronized Optional<SessionTokenRecord> find(String jti) { return Optional.ofNullable(records.get(jti)); }
        @Override public synchronized boolean revoke(String jti, String userId, long revokedAt) {
            SessionTokenRecord current = records.get(jti);
            if (current == null || current.revoked() || !current.userId().equals(userId)) return false;
            records.put(jti, new SessionTokenRecord(jti, userId, current.issuedAt(), current.expiresAt(), revokedAt));
            return true;
        }
        @Override public synchronized int revokeAllForUser(String userId, long revokedAt) {
            int changed = 0;
            for (var entry : new java.util.ArrayList<>(records.entrySet())) {
                SessionTokenRecord current = entry.getValue();
                if (current.userId().equals(userId) && !current.revoked()) {
                    records.put(entry.getKey(), new SessionTokenRecord(current.jti(), current.userId(),
                            current.issuedAt(), current.expiresAt(), revokedAt));
                    changed++;
                }
            }
            return changed;
        }
        @Override public int deleteExpiredBefore(long nowEpochSeconds, int limit) { return 0; }
    }
}
''')

write("core/src/test/java/icu/funkye/clever/auth/AuthApiSessionLogoutTest.java", r'''package icu.funkye.clever.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class AuthApiSessionLogoutTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String JWT_SECRET = "logout-test-secret-logout-test-secret-123456";

    @Test
    void successfulLoginRegistersJtiAndLogoutRevokesIt() throws Exception {
        long nowMillis = Instant.now().toEpochMilli();
        AtomicLong now = new AtomicLong(nowMillis);
        MemorySessionStore sessionStore = new MemorySessionStore();
        SessionTokenService sessions = new SessionTokenService(sessionStore, () -> now.get() / 1000L);
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        AuthApi api = new AuthApi(identity(user()), jwt, 3600, new AllowLoginStore(),
                new LoginProtectionSettings(10, Duration.ofSeconds(60), Duration.ZERO), sessions,
                now::get, System::nanoTime, ignored -> { });

        GatewayResponse login = api.login(jsonRequest("alice", "correct-password-123"));
        assertThat(login.status()).isEqualTo(200);
        String token = JSON.readTree(login.body()).path("access_token").asText();
        LocalJwtService.TokenClaims claims = jwt.verify(token);
        assertThat(sessionStore.find(claims.jti())).isPresent();
        assertThat(sessions.requireActive(claims).jti()).isEqualTo(claims.jti());

        GatewayResponse logout = api.logout(bearerRequest(token));
        assertThat(logout.status()).isEqualTo(204);
        assertThat(logout.headers()).containsEntry("cache-control", "no-store").containsEntry("pragma", "no-cache");
        assertThat(sessionStore.find(claims.jti())).get().extracting(SessionTokenRecord::revoked).isEqualTo(true);
        assertThatThrownByAuth(() -> sessions.requireActive(claims));
    }

    @Test
    void logoutRejectsApiTokenAndUnknownSessionWithoutLeakingCatalogState() throws Exception {
        long now = Instant.now().getEpochSecond();
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        MemorySessionStore store = new MemorySessionStore();
        SessionTokenService sessions = new SessionTokenService(store, () -> now);
        AuthApi api = new AuthApi(identity(user()), jwt, 3600, new AllowLoginStore(),
                new LoginProtectionSettings(10, Duration.ofSeconds(60), Duration.ZERO), sessions,
                () -> now * 1000L, System::nanoTime, ignored -> { });

        String unregisteredSession = jwt.issueSessionToken("user-1", null, now, now + 3600);
        GatewayResponse unknown = api.logout(bearerRequest(unregisteredSession));
        assertThat(unknown.status()).isEqualTo(401);
        assertThat(new String(unknown.body(), StandardCharsets.UTF_8)).isEqualTo("{\"detail\":\"Invalid session\"}");

        ApiTokenRecord apiRecord = new ApiTokenRecord("api-jti", "user-1", java.util.Set.of("tools.read"),
                null, false, now, now + 3600, 0);
        String apiToken = jwt.issueApiToken(apiRecord);
        GatewayResponse wrongUse = api.logout(bearerRequest(apiToken));
        assertThat(wrongUse.status()).isEqualTo(401);
        assertThat(wrongUse.body()).isEqualTo(unknown.body());
    }

    private static void assertThatThrownByAuth(Throwing action) throws Exception {
        try {
            action.run();
            throw new AssertionError("expected AuthenticationException");
        } catch (AuthenticationException expected) { }
    }

    private static IdentityStore identity(UserRecord user) {
        return (IdentityStore) Proxy.newProxyInstance(IdentityStore.class.getClassLoader(),
                new Class<?>[]{IdentityStore.class}, (proxy, method, args) -> {
                    if (method.getName().equals("findUserByLogin")) return Optional.ofNullable(user);
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private static UserRecord user() {
        char[] password = "correct-password-123".toCharArray();
        try {
            return new UserRecord("user-1", "alice", null, null, PasswordHasher.hash(password), true, false, 1, 1, 0);
        } finally { java.util.Arrays.fill(password, '\0'); }
    }

    private static GatewayRequest jsonRequest(String login, String password) {
        String json = "{\"username\":\"" + login + "\",\"password\":\"" + password + "\"}";
        return new GatewayRequest("POST", "/auth/login", null,
                Map.of("content-type", List.of("application/json")), json.getBytes(StandardCharsets.UTF_8), null);
    }

    private static GatewayRequest bearerRequest(String token) {
        return new GatewayRequest("POST", "/auth/logout", null,
                Map.of("authorization", List.of("Bearer " + token)), new byte[0], null);
    }

    @FunctionalInterface private interface Throwing { void run() throws Exception; }

    private static final class AllowLoginStore implements LoginProtectionStore {
        @Override public boolean isLocked(String userId, long nowEpochMillis) { return false; }
        @Override public LoginFailure recordFailure(String userId, long nowEpochMillis, int maxFailedAttempts, long lockoutMillis) {
            return new LoginFailure(1, 0);
        }
        @Override public boolean acceptSuccess(String userId, long nowEpochMillis) { return true; }
    }

    private static final class MemorySessionStore implements SessionTokenStore {
        private final Map<String, SessionTokenRecord> records = new HashMap<>();
        @Override public synchronized void create(SessionTokenRecord record) { records.put(record.jti(), record); }
        @Override public synchronized Optional<SessionTokenRecord> find(String jti) { return Optional.ofNullable(records.get(jti)); }
        @Override public synchronized boolean revoke(String jti, String userId, long revokedAt) {
            SessionTokenRecord current = records.get(jti);
            if (current == null || current.revoked() || !current.userId().equals(userId)) return false;
            records.put(jti, new SessionTokenRecord(jti, userId, current.issuedAt(), current.expiresAt(), revokedAt));
            return true;
        }
        @Override public int revokeAllForUser(String userId, long revokedAt) { return 0; }
        @Override public int deleteExpiredBefore(long nowEpochSeconds, int limit) { return 0; }
    }
}
''')

# JDBC store tests.
write("core/src/test/java/icu/funkye/clever/persistence/JdbcSessionTokenStoreTest.java", r'''package icu.funkye.clever.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import icu.funkye.clever.auth.SessionTokenRecord;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class JdbcSessionTokenStoreTest {
    @Test
    void createFindAndRevokeAreExactAndIdempotent() throws Exception {
        Fixture f = fixture();
        SessionTokenRecord record = new SessionTokenRecord("jti-one", f.userId, 1_000, 2_000, 0);
        f.store.create(record);
        assertThat(f.store.find("jti-one")).contains(record);
        assertThat(f.store.revoke("jti-one", "other-user", 1_500)).isFalse();
        assertThat(f.store.revoke("jti-one", f.userId, 1_500)).isTrue();
        assertThat(f.store.revoke("jti-one", f.userId, 1_501)).isFalse();
        assertThat(f.store.find("jti-one")).get().extracting(SessionTokenRecord::revokedAt).isEqualTo(1_500L);
    }

    @Test
    void revokeAllAndBoundedExpiryCleanupDoNotTouchOtherUsersOrLiveSessions() throws Exception {
        Fixture f = fixture();
        String otherUser = insertUser(f.dataSource, "other");
        f.store.create(new SessionTokenRecord("old-a", f.userId, 100, 200, 0));
        f.store.create(new SessionTokenRecord("old-b", f.userId, 100, 200, 0));
        f.store.create(new SessionTokenRecord("live-a", f.userId, 100, 5_000, 0));
        f.store.create(new SessionTokenRecord("live-b", otherUser, 100, 5_000, 0));
        assertThat(f.store.deleteExpiredBefore(300, 1)).isEqualTo(1);
        assertThat(f.store.find("old-a").isPresent() ^ f.store.find("old-b").isPresent()).isTrue();
        assertThat(f.store.revokeAllForUser(f.userId, 400)).isEqualTo(2);
        assertThat(f.store.find("live-a")).get().extracting(SessionTokenRecord::revokedAt).isEqualTo(400L);
        assertThat(f.store.find("live-b")).get().extracting(SessionTokenRecord::revoked).isEqualTo(false);
        assertThat(f.store.deleteExpiredBefore(300, 10)).isEqualTo(1);
    }

    private static Fixture fixture() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:session_" + suffix + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2, List.of(new AuthJdbcModule())).migrate();
        String userId = insertUser(ds, "main");
        return new Fixture(ds, new JdbcSessionTokenStore(ds), userId);
    }

    private static String insertUser(DataSource ds, String prefix) throws Exception {
        String id = UUID.randomUUID().toString();
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) "
                    + "VALUES ('" + id + "','" + prefix + "-" + id.substring(0, 8) + "',NULL,NULL,NULL,TRUE,FALSE,1,1,0)");
        }
        return id;
    }

    private record Fixture(DataSource dataSource, JdbcSessionTokenStore store, String userId) { }

    private record DriverManagerDataSource(String url, String username, String password) implements DataSource {
        @Override public Connection getConnection() throws SQLException { return DriverManager.getConnection(url, username, password); }
        @Override public Connection getConnection(String user, String pass) throws SQLException { return DriverManager.getConnection(url, user, pass); }
        @Override public PrintWriter getLogWriter() { return null; }
        @Override public void setLogWriter(PrintWriter out) { }
        @Override public void setLoginTimeout(int seconds) { DriverManager.setLoginTimeout(seconds); }
        @Override public int getLoginTimeout() { return DriverManager.getLoginTimeout(); }
        @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { throw new SQLFeatureNotSupportedException(); }
        @Override public <T> T unwrap(Class<T> iface) throws SQLException { throw new SQLException("not a wrapper"); }
        @Override public boolean isWrapperFor(Class<?> iface) { return false; }
    }
}
''')

write("core/src/test/java/icu/funkye/clever/persistence/JdbcSessionTokenCrossDatabaseTest.java", r'''package icu.funkye.clever.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import icu.funkye.clever.auth.SessionTokenRecord;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class JdbcSessionTokenCrossDatabaseTest {
    @Test void mysql() throws Exception {
        exercise("CLEVER_TEST_MYSQL_URL", "CLEVER_TEST_MYSQL_USER", "CLEVER_TEST_MYSQL_PASSWORD", StandardDatabaseDialect.MYSQL);
    }

    @Test void postgres() throws Exception {
        exercise("CLEVER_TEST_POSTGRES_URL", "CLEVER_TEST_POSTGRES_USER", "CLEVER_TEST_POSTGRES_PASSWORD", StandardDatabaseDialect.POSTGRESQL);
    }

    private static void exercise(String urlName, String userName, String passwordName,
                                 StandardDatabaseDialect dialect) throws Exception {
        String url = System.getenv(urlName);
        assumeTrue(url != null && !url.isBlank(), urlName + " not configured");
        DataSource ds = new DriverManagerDataSource(url, System.getenv(userName), System.getenv(passwordName));
        new JdbcSchemaMigrator(ds, dialect, List.of(new AuthJdbcModule())).migrate();
        String userId = UUID.randomUUID().toString();
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) "
                    + "VALUES ('" + userId + "','session-" + userId.substring(0, 8) + "',NULL,NULL,NULL,TRUE,FALSE,1,1,0)");
        }
        JdbcSessionTokenStore store = new JdbcSessionTokenStore(ds);
        SessionTokenRecord record = new SessionTokenRecord("jti-" + userId, userId, 1_000, 2_000, 0);
        store.create(record);
        assertThat(store.find(record.jti())).contains(record);
        assertThat(store.revoke(record.jti(), userId, 1_500)).isTrue();
        assertThat(store.find(record.jti())).get().extracting(SessionTokenRecord::revokedAt).isEqualTo(1_500L);
        assertThat(store.deleteExpiredBefore(2_000, 32)).isEqualTo(1);
        assertThat(store.find(record.jti())).isEmpty();
    }

    private record DriverManagerDataSource(String url, String username, String password) implements DataSource {
        @Override public Connection getConnection() throws SQLException { return DriverManager.getConnection(url, username, password); }
        @Override public Connection getConnection(String user, String pass) throws SQLException { return DriverManager.getConnection(url, user, pass); }
        @Override public PrintWriter getLogWriter() { return null; }
        @Override public void setLogWriter(PrintWriter out) { }
        @Override public void setLoginTimeout(int seconds) { DriverManager.setLoginTimeout(seconds); }
        @Override public int getLoginTimeout() { return DriverManager.getLoginTimeout(); }
        @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { throw new SQLFeatureNotSupportedException(); }
        @Override public <T> T unwrap(Class<T> iface) throws SQLException { throw new SQLException("not a wrapper"); }
        @Override public boolean isWrapperFor(Class<?> iface) { return false; }
    }
}
''')

print("implemented authoritative JDBC session JTI catalog and logout")
