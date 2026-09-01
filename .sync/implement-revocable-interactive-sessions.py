from pathlib import Path

ROOT = Path('.')

def write(path: str, content: str) -> None:
    p = ROOT / path
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(content)

write('core/src/main/java/icu/funkye/clever/auth/SessionRecord.java', '''package icu.funkye.clever.auth;

/** Authoritative server-side metadata for one interactive bearer session. The bearer itself is never persisted. */
public record SessionRecord(String jti, String subject, long issuedAt, long expiresAt, Long revokedAt) {
    public SessionRecord {
        if (jti == null || jti.isBlank()) throw new IllegalArgumentException("session jti is required");
        if (subject == null || subject.isBlank()) throw new IllegalArgumentException("session subject is required");
        if (expiresAt <= issuedAt) throw new IllegalArgumentException("session expiry must be after issue time");
        if (revokedAt != null && revokedAt < issuedAt) {
            throw new IllegalArgumentException("session revocation cannot precede issue time");
        }
    }

    public boolean revoked() { return revokedAt != null; }
}
''')

write('core/src/main/java/icu/funkye/clever/auth/SessionStore.java', '''package icu.funkye.clever.auth;

import java.util.Optional;

/** Authoritative catalog for revocable interactive sessions. Implementations must never persist bearer JWT bytes. */
public interface SessionStore {
    SessionRecord create(SessionRecord record) throws Exception;
    Optional<SessionRecord> find(String jti) throws Exception;
    boolean revoke(String jti, String subject, long revokedAt) throws Exception;
}
''')

write('core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcSessionStore.java', '''package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.SessionRecord;
import icu.funkye.clever.auth.SessionStore;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Types;
import java.util.Optional;
import javax.sql.DataSource;

/** JDBC interactive-session catalog. Only identifiers and lifecycle timestamps are stored, never bearer JWTs. */
public final class JdbcSessionStore implements SessionStore {
    private final DataSource dataSource;

    public JdbcSessionStore(DataSource dataSource) {
        this.dataSource = java.util.Objects.requireNonNull(dataSource, "dataSource");
    }

    @Override
    public SessionRecord create(SessionRecord record) throws Exception {
        String sql = "INSERT INTO clever_session (jti,user_id,issued_at,expires_at,revoked_at) VALUES (?,?,?,?,?)";
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, record.jti());
            ps.setString(2, record.subject());
            ps.setLong(3, record.issuedAt());
            ps.setLong(4, record.expiresAt());
            if (record.revokedAt() == null) ps.setNull(5, Types.BIGINT); else ps.setLong(5, record.revokedAt());
            if (ps.executeUpdate() != 1) throw new IllegalStateException("Interactive session was not persisted");
        }
        return record;
    }

    @Override
    public Optional<SessionRecord> find(String jti) throws Exception {
        if (jti == null || jti.isBlank()) return Optional.empty();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT jti,user_id,issued_at,expires_at,revoked_at FROM clever_session WHERE jti=?")) {
            ps.setString(1, jti);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    @Override
    public boolean revoke(String jti, String subject, long revokedAt) throws Exception {
        String sql = "UPDATE clever_session SET revoked_at=? WHERE jti=? AND user_id=? AND revoked_at IS NULL";
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, revokedAt);
            ps.setString(2, jti);
            ps.setString(3, subject);
            return ps.executeUpdate() == 1;
        }
    }

    private static SessionRecord read(ResultSet rs) throws Exception {
        long revoked = rs.getLong("revoked_at");
        Long revokedAt = rs.wasNull() ? null : revoked;
        return new SessionRecord(rs.getString("jti"), rs.getString("user_id"),
                rs.getLong("issued_at"), rs.getLong("expires_at"), revokedAt);
    }
}
''')

write('core/src/main/java/icu/funkye/clever/persistence/AuthJdbcModule.java', '''package icu.funkye.clever.persistence;

import icu.funkye.clever.auth.LoginProtectionStore;
import icu.funkye.clever.auth.SessionStore;
import icu.funkye.clever.persistence.jdbc.JdbcLoginProtectionStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionStore;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

/** Independent JDBC module for interactive authentication lifecycle state. */
public final class AuthJdbcModule implements JdbcStoreModule, JdbcMigrationModule {
    @Override public String id() { return "auth"; }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        stores.add(LoginProtectionStore.class, new JdbcLoginProtectionStore(context.dataSource()))
                .add(SessionStore.class, new JdbcSessionStore(context.dataSource()));
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(
                new JdbcMigration(1, "Durable interactive login failure lockout", AuthJdbcModule::createLoginFailureTable),
                new JdbcMigration(2, "Revocable interactive session catalog", AuthJdbcModule::createSessionTable));
    }

    private static void createLoginFailureTable(Connection connection) throws java.sql.SQLException {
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

    private static void createSessionTable(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS clever_session (
                      jti VARCHAR(128) PRIMARY KEY,
                      user_id VARCHAR(36) NOT NULL,
                      issued_at BIGINT NOT NULL,
                      expires_at BIGINT NOT NULL,
                      revoked_at BIGINT NULL,
                      FOREIGN KEY(user_id) REFERENCES clever_user(id) ON DELETE CASCADE
                    )
                    """);
        }
    }
}
''')

# Local JWT: preserve the existing convenience API but add an explicit JTI issuer so the catalog row and token are atomic at the API boundary.
p = ROOT / 'core/src/main/java/icu/funkye/clever/auth/LocalJwtService.java'
s = p.read_text()
old = '''    /** Issue an interactive local session. Authorization is intentionally absent from the token. */\n    public String issueSessionToken(String subject, Set<String> narrowedTeams, long issuedAt, long expiresAt) {\n        requireConfigured();\n        if (subject == null || subject.isBlank()) throw new IllegalArgumentException("session subject is required");\n        if (expiresAt <= issuedAt) throw new IllegalArgumentException("session expiry must be after issue time");\n        ObjectNode header = JSON.createObjectNode().put("alg", "HS256").put("typ", "JWT");\n        ObjectNode claims = JSON.createObjectNode();\n        claims.put("iss", ISSUER);\n        claims.put("sub", subject);\n        claims.put("jti", java.util.UUID.randomUUID().toString());\n        claims.put("iat", issuedAt);\n        claims.put("exp", expiresAt);\n        claims.put("token_use", "session");\n        // An omitted teams claim means "do not narrow". The database remains authoritative.\n        if (narrowedTeams != null) claims.set("teams", JSON.valueToTree(narrowedTeams));\n        return sign(header, claims);\n    }\n'''
new = '''    /** Issue an interactive local session. Authorization is intentionally absent from the token. */\n    public String issueSessionToken(String subject, Set<String> narrowedTeams, long issuedAt, long expiresAt) {\n        return issueSessionToken(subject, narrowedTeams, java.util.UUID.randomUUID().toString(), issuedAt, expiresAt);\n    }\n\n    /** Issue a session with an explicit server-generated JTI so it can be bound to the authoritative catalog. */\n    public String issueSessionToken(String subject, Set<String> narrowedTeams, String jti, long issuedAt, long expiresAt) {\n        requireConfigured();\n        if (subject == null || subject.isBlank()) throw new IllegalArgumentException("session subject is required");\n        if (jti == null || jti.isBlank()) throw new IllegalArgumentException("session jti is required");\n        if (expiresAt <= issuedAt) throw new IllegalArgumentException("session expiry must be after issue time");\n        ObjectNode header = JSON.createObjectNode().put("alg", "HS256").put("typ", "JWT");\n        ObjectNode claims = JSON.createObjectNode();\n        claims.put("iss", ISSUER);\n        claims.put("sub", subject);\n        claims.put("jti", jti);\n        claims.put("iat", issuedAt);\n        claims.put("exp", expiresAt);\n        claims.put("token_use", "session");\n        // An omitted teams claim means "do not narrow". The database remains authoritative.\n        if (narrowedTeams != null) claims.set("teams", JSON.valueToTree(narrowedTeams));\n        return sign(header, claims);\n    }\n'''
if old not in s:
    raise SystemExit('LocalJwtService session issuer changed')
p.write_text(s.replace(old, new, 1))

# AuthService: runtime must consult the authoritative session catalog on every request.
p = ROOT / 'core/src/main/java/icu/funkye/clever/auth/AuthService.java'
s = p.read_text()
s = s.replace('''    private final ApiTokenStore tokenStore;\n    private final IdentityStore identities;\n''', '''    private final ApiTokenStore tokenStore;\n    private final SessionStore sessionStore;\n    private final IdentityStore identities;\n''', 1)
old_ctor = '''    public AuthService(CleverConfig config, LocalJwtService jwt, ApiTokenStore tokenStore, IdentityStore identities) {\n        this.bootstrapToken = config.managementBootstrapToken();\n        this.jwt = jwt;\n        this.tokenStore = tokenStore;\n        this.identities = identities;\n        this.oidc = new OidcAuthenticator(config);\n        this.oidcJitProvisioning = config.oidcJitProvisioning();\n    }\n'''
new_ctor = '''    /** Compatibility constructor. Interactive sessions fail closed unless an authoritative SessionStore is supplied. */\n    public AuthService(CleverConfig config, LocalJwtService jwt, ApiTokenStore tokenStore, IdentityStore identities) {\n        this(config, jwt, tokenStore, null, identities);\n    }\n\n    public AuthService(CleverConfig config, LocalJwtService jwt, ApiTokenStore tokenStore,\n                       SessionStore sessionStore, IdentityStore identities) {\n        this.bootstrapToken = config.managementBootstrapToken();\n        this.jwt = jwt;\n        this.tokenStore = tokenStore;\n        this.sessionStore = sessionStore;\n        this.identities = identities;\n        this.oidc = new OidcAuthenticator(config);\n        this.oidcJitProvisioning = config.oidcJitProvisioning();\n    }\n\n    /** Package-private local-JWT constructor for deterministic authentication tests. */\n    AuthService(LocalJwtService jwt, ApiTokenStore tokenStore, SessionStore sessionStore, IdentityStore identities) {\n        this.bootstrapToken = Optional.empty();\n        this.jwt = jwt;\n        this.tokenStore = tokenStore;\n        this.sessionStore = sessionStore;\n        this.identities = identities;\n        this.oidc = null;\n        this.oidcJitProvisioning = false;\n    }\n'''
if old_ctor not in s:
    raise SystemExit('AuthService constructor changed')
s = s.replace(old_ctor, new_ctor, 1)
s = s.replace('''            if (!oidc.configured()) throw localJwtError;\n''', '''            if (oidc == null || !oidc.configured()) throw localJwtError;\n''', 1)
old_session = '''        if ("session".equals(claims.tokenUse())) {\n            try {\n                return identities.resolveSessionPrincipal(\n                        claims.subject(), claims.teams(), claims.teamsClaimPresent());\n            } catch (AuthenticationException e) {\n                throw e;\n            } catch (Exception e) {\n                throw new AuthenticationException("Session identity store unavailable");\n            }\n        }\n'''
new_session = '''        if ("session".equals(claims.tokenUse())) {\n            if (sessionStore == null) throw new AuthenticationException("Session catalog unavailable");\n            SessionRecord record;\n            try {\n                record = sessionStore.find(claims.jti())\n                        .orElseThrow(() -> new AuthenticationException("Unknown session"));\n            } catch (AuthenticationException e) {\n                throw e;\n            } catch (Exception e) {\n                throw new AuthenticationException("Session catalog unavailable");\n            }\n            long now = Instant.now().getEpochSecond();\n            requireActiveSession(record, claims, now);\n            try {\n                return identities.resolveSessionPrincipal(\n                        claims.subject(), claims.teams(), claims.teamsClaimPresent());\n            } catch (AuthenticationException e) {\n                throw e;\n            } catch (Exception e) {\n                throw new AuthenticationException("Session identity store unavailable");\n            }\n        }\n'''
if old_session not in s:
    raise SystemExit('AuthService session path changed')
s = s.replace(old_session, new_session, 1)
needle = '''    private static boolean equalNullable(Object a, Object b) {\n'''
helper = '''    static void requireActiveSession(SessionRecord record, LocalJwtService.TokenClaims claims, long now)\n            throws AuthenticationException {\n        if (record.revoked() || record.expiresAt() <= now) {\n            throw new AuthenticationException("Session revoked or expired");\n        }\n        if (!record.jti().equals(claims.jti()) || !record.subject().equals(claims.subject())\n                || record.issuedAt() != claims.issuedAt() || record.expiresAt() != claims.expiresAt()) {\n            throw new AuthenticationException("Session claims do not match the authoritative catalog");\n        }\n    }\n\n'''
if needle not in s:
    raise SystemExit('AuthService helper insertion point changed')
s = s.replace(needle, helper + needle, 1)
p.write_text(s)

# AuthApi: bind login issuance to the catalog and add idempotent current-session logout.
p = ROOT / 'core/src/main/java/icu/funkye/clever/auth/AuthApi.java'
s = p.read_text()
s = s.replace('''    private final long sessionTtlSeconds;\n    private final LoginProtectionStore loginProtection;\n''', '''    private final long sessionTtlSeconds;\n    private final SessionStore sessions;\n    private final LoginProtectionStore loginProtection;\n''', 1)
old = '''    public AuthApi(IdentityStore identities, LocalJwtService jwt, CleverConfig config,\n                   LoginProtectionStore loginProtection, LoginProtectionSettings loginSettings) {\n        this(identities, jwt, config.sessionTtl().toSeconds(), loginProtection, loginSettings,\n                System::currentTimeMillis, System::nanoTime, LockSupport::parkNanos);\n    }\n\n    AuthApi(IdentityStore identities, LocalJwtService jwt, long sessionTtlSeconds,\n            LoginProtectionStore loginProtection, LoginProtectionSettings loginSettings,\n            LongSupplier epochMillis, LongSupplier nanoTime, LongConsumer parkNanos) {\n        this.identities = java.util.Objects.requireNonNull(identities, "identities");\n        this.jwt = java.util.Objects.requireNonNull(jwt, "jwt");\n        if (sessionTtlSeconds <= 0) throw new IllegalArgumentException("sessionTtlSeconds must be positive");\n        this.sessionTtlSeconds = sessionTtlSeconds;\n        this.loginProtection = java.util.Objects.requireNonNull(loginProtection, "loginProtection");\n        this.loginSettings = java.util.Objects.requireNonNull(loginSettings, "loginSettings");\n        this.epochMillis = java.util.Objects.requireNonNull(epochMillis, "epochMillis");\n        this.nanoTime = java.util.Objects.requireNonNull(nanoTime, "nanoTime");\n        this.parkNanos = java.util.Objects.requireNonNull(parkNanos, "parkNanos");\n    }\n'''
new = '''    /** Compatibility constructor. Successful login fails closed until a SessionStore is wired. */\n    public AuthApi(IdentityStore identities, LocalJwtService jwt, CleverConfig config,\n                   LoginProtectionStore loginProtection, LoginProtectionSettings loginSettings) {\n        this(identities, jwt, config.sessionTtl().toSeconds(), null, loginProtection, loginSettings,\n                System::currentTimeMillis, System::nanoTime, LockSupport::parkNanos);\n    }\n\n    public AuthApi(IdentityStore identities, LocalJwtService jwt, CleverConfig config, SessionStore sessions,\n                   LoginProtectionStore loginProtection, LoginProtectionSettings loginSettings) {\n        this(identities, jwt, config.sessionTtl().toSeconds(), sessions, loginProtection, loginSettings,\n                System::currentTimeMillis, System::nanoTime, LockSupport::parkNanos);\n    }\n\n    AuthApi(IdentityStore identities, LocalJwtService jwt, long sessionTtlSeconds, SessionStore sessions,\n            LoginProtectionStore loginProtection, LoginProtectionSettings loginSettings,\n            LongSupplier epochMillis, LongSupplier nanoTime, LongConsumer parkNanos) {\n        this.identities = java.util.Objects.requireNonNull(identities, "identities");\n        this.jwt = java.util.Objects.requireNonNull(jwt, "jwt");\n        if (sessionTtlSeconds <= 0) throw new IllegalArgumentException("sessionTtlSeconds must be positive");\n        this.sessionTtlSeconds = sessionTtlSeconds;\n        this.sessions = sessions;\n        this.loginProtection = java.util.Objects.requireNonNull(loginProtection, "loginProtection");\n        this.loginSettings = java.util.Objects.requireNonNull(loginSettings, "loginSettings");\n        this.epochMillis = java.util.Objects.requireNonNull(epochMillis, "epochMillis");\n        this.nanoTime = java.util.Objects.requireNonNull(nanoTime, "nanoTime");\n        this.parkNanos = java.util.Objects.requireNonNull(parkNanos, "parkNanos");\n    }\n'''
if old not in s:
    raise SystemExit('AuthApi constructors changed')
s = s.replace(old, new, 1)
s = s.replace('''    public void register(Router router) {\n        router.post("/auth/login", this::login);\n    }\n''', '''    public void register(Router router) {\n        router.post("/auth/login", this::login);\n        router.post("/auth/logout", this::logout);\n    }\n''', 1)
old_issue = '''            long nowSeconds = Math.floorDiv(successNow, 1_000L);\n            long expires = Math.addExact(nowSeconds, sessionTtlSeconds);\n            String accessToken = jwt.issueSessionToken(user.id(), null, nowSeconds, expires);\n            ObjectNode body = JSON.createObjectNode();\n'''
new_issue = '''            if (sessions == null) return error(503, "Interactive session catalog is required");\n            long nowSeconds = Math.floorDiv(successNow, 1_000L);\n            long expires = Math.addExact(nowSeconds, sessionTtlSeconds);\n            String jti = java.util.UUID.randomUUID().toString();\n            String accessToken = jwt.issueSessionToken(user.id(), null, jti, nowSeconds, expires);\n            sessions.create(new SessionRecord(jti, user.id(), nowSeconds, expires, null));\n            ObjectNode body = JSON.createObjectNode();\n'''
if old_issue not in s:
    raise SystemExit('AuthApi issuance changed')
s = s.replace(old_issue, new_issue, 1)
insert = '''\n    GatewayResponse logout(GatewayRequest request) {\n        if (!jwt.configured()) return error(503, "CLEVER_JWT_SECRET is required for interactive sessions");\n        if (sessions == null) return error(503, "Interactive session catalog is required");\n        try {\n            String authorization = request.header("authorization");\n            if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {\n                return unauthorized("Valid session bearer token required");\n            }\n            String raw = authorization.substring(7).trim();\n            if (raw.isEmpty()) return unauthorized("Valid session bearer token required");\n            LocalJwtService.TokenClaims claims = jwt.verify(raw);\n            if (!"session".equals(claims.tokenUse())) return unauthorized("Valid session bearer token required");\n            SessionRecord record = sessions.find(claims.jti()).orElse(null);\n            if (record == null) return unauthorized("Invalid or revoked session");\n            long nowSeconds = Math.floorDiv(epochMillis.getAsLong(), 1_000L);\n            try {\n                AuthService.requireActiveSession(record, claims, nowSeconds);\n            } catch (AuthenticationException revoked) {\n                if (record.revoked() && sameSession(record, claims)) return logoutSuccess();\n                return unauthorized("Invalid or revoked session");\n            }\n            if (!sessions.revoke(record.jti(), record.subject(), nowSeconds)) {\n                SessionRecord latest = sessions.find(record.jti()).orElse(null);\n                if (latest == null || !latest.revoked() || !sameSession(latest, claims)) {\n                    return unauthorized("Invalid or revoked session");\n                }\n            }\n            return logoutSuccess();\n        } catch (AuthenticationException | IllegalArgumentException e) {\n            return unauthorized("Invalid or revoked session");\n        } catch (Exception e) {\n            return error(500, "Authentication service unavailable");\n        }\n    }\n\n    private static boolean sameSession(SessionRecord record, LocalJwtService.TokenClaims claims) {\n        return record.jti().equals(claims.jti()) && record.subject().equals(claims.subject())\n                && record.issuedAt() == claims.issuedAt() && record.expiresAt() == claims.expiresAt();\n    }\n\n    private static GatewayResponse logoutSuccess() {\n        return new GatewayResponse(204, Map.of("cache-control", "no-store", "pragma", "no-cache"), new byte[0]);\n    }\n'''
needle = '''\n    private GatewayResponse invalidCredentials(long startedNanos) {\n'''
if needle not in s:
    raise SystemExit('AuthApi logout insertion point changed')
s = s.replace(needle, insert + needle, 1)
p.write_text(s)

# Runtime wiring: production always supplies the JDBC session catalog.
p = ROOT / 'core/src/main/java/icu/funkye/clever/CleverApplication.java'
s = p.read_text()
s = s.replace('''import icu.funkye.clever.auth.PasswordHasher;\nimport icu.funkye.clever.auth.TokenApi;\n''', '''import icu.funkye.clever.auth.PasswordHasher;\nimport icu.funkye.clever.auth.SessionStore;\nimport icu.funkye.clever.auth.TokenApi;\n''', 1)
s = s.replace('''        LoginProtectionStore loginProtection = stores.require(LoginProtectionStore.class);\n        LoginProtectionSettings loginProtectionSettings = LoginProtectionSettings.fromSystem();\n''', '''        LoginProtectionStore loginProtection = stores.require(LoginProtectionStore.class);\n        SessionStore sessionStore = stores.require(SessionStore.class);\n        LoginProtectionSettings loginProtectionSettings = LoginProtectionSettings.fromSystem();\n''', 1)
s = s.replace('''        AuthService auth = new AuthService(config, jwt, tokenStore, identities);\n''', '''        AuthService auth = new AuthService(config, jwt, tokenStore, sessionStore, identities);\n''', 1)
s = s.replace('''        new AuthApi(identities, jwt, config, loginProtection, loginProtectionSettings).register(router);\n''', '''        new AuthApi(identities, jwt, config, sessionStore, loginProtection, loginProtectionSettings).register(router);\n''', 1)
p.write_text(s)

# Existing login-protection tests now share an explicit in-memory catalog, preserving their original focus.
p = ROOT / 'core/src/test/java/icu/funkye/clever/auth/AuthApiLoginProtectionTest.java'
s = p.read_text()
s = s.replace('''        AuthApi api = new AuthApi(identity(user), new LocalJwtService(Optional.of(JWT_SECRET)), 3600,\n                protection, new LoginProtectionSettings(10, Duration.ofSeconds(60), Duration.ZERO),\n''', '''        AuthApi api = new AuthApi(identity(user), new LocalJwtService(Optional.of(JWT_SECRET)), 3600,\n                new InMemorySessionStore(), protection, new LoginProtectionSettings(10, Duration.ofSeconds(60), Duration.ZERO),\n''', 1)
s = s.replace('''        return new AuthApi(identities, new LocalJwtService(Optional.of(JWT_SECRET)), 3600,\n                protection, settings, now::get, nanos::get, park);\n''', '''        return new AuthApi(identities, new LocalJwtService(Optional.of(JWT_SECRET)), 3600,\n                new InMemorySessionStore(), protection, settings, now::get, nanos::get, park);\n''', 1)
needle = '''    private static final class InMemoryLoginProtectionStore implements LoginProtectionStore {\n'''
helper = '''    private static final class InMemorySessionStore implements SessionStore {\n        private final java.util.Map<String, SessionRecord> sessions = new java.util.HashMap<>();\n        @Override public synchronized SessionRecord create(SessionRecord record) { sessions.put(record.jti(), record); return record; }\n        @Override public synchronized Optional<SessionRecord> find(String jti) { return Optional.ofNullable(sessions.get(jti)); }\n        @Override public synchronized boolean revoke(String jti, String subject, long revokedAt) {\n            SessionRecord record = sessions.get(jti);\n            if (record == null || record.revoked() || !record.subject().equals(subject)) return false;\n            sessions.put(jti, new SessionRecord(record.jti(), record.subject(), record.issuedAt(), record.expiresAt(), revokedAt));\n            return true;\n        }\n    }\n\n'''
if needle not in s:
    raise SystemExit('AuthApiLoginProtectionTest insertion point changed')
s = s.replace(needle, helper + needle, 1)
p.write_text(s)

write('core/src/test/java/icu/funkye/clever/auth/RevocableSessionAuthTest.java', '''package icu.funkye.clever.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import icu.funkye.clever.routing.GatewayRequest;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class RevocableSessionAuthTest {
    private static final String JWT_SECRET = "revocable-session-test-secret-1234567890";

    @Test
    void sessionMustExistInCatalogAndRevocationTakesEffectImmediately() throws Exception {
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        InMemorySessionStore sessions = new InMemorySessionStore();
        AuthService auth = new AuthService(jwt, apiTokens(), sessions, identities());
        long now = Instant.now().getEpochSecond();
        String jti = "session-1";
        String token = jwt.issueSessionToken("user-1", null, jti, now, now + 3600);
        GatewayRequest request = bearer(token);

        assertThatThrownBy(() -> auth.authenticate(request))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("Unknown session");

        sessions.create(new SessionRecord(jti, "user-1", now, now + 3600, null));
        Principal principal = auth.authenticate(request);
        assertThat(principal.subject()).isEqualTo("user-1");
        assertThat(principal.credentialType()).isEqualTo(CredentialType.SESSION);

        assertThat(sessions.revoke(jti, "user-1", now + 1)).isTrue();
        assertThatThrownBy(() -> auth.authenticate(request))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("revoked or expired");
    }

    @Test
    void authoritativeBindingRejectsJwtCatalogMismatch() throws Exception {
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        InMemorySessionStore sessions = new InMemorySessionStore();
        AuthService auth = new AuthService(jwt, apiTokens(), sessions, identities());
        long now = Instant.now().getEpochSecond();
        String token = jwt.issueSessionToken("user-1", null, "session-2", now, now + 3600);
        sessions.create(new SessionRecord("session-2", "user-1", now - 1, now + 3600, null));

        assertThatThrownBy(() -> auth.authenticate(bearer(token)))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("do not match the authoritative catalog");
    }

    @Test
    void loginPersistsJtiAndLogoutIsIdempotentThenAuthenticationFails() throws Exception {
        UserRecord user = user();
        InMemorySessionStore sessions = new InMemorySessionStore();
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        long nowMillis = Instant.now().toEpochMilli();
        AuthApi api = new AuthApi(loginIdentity(user), jwt, 3600, sessions, new NoopLoginProtectionStore(),
                new LoginProtectionSettings(5, java.time.Duration.ofMinutes(1), java.time.Duration.ZERO),
                () -> nowMillis, System::nanoTime, ignored -> { });

        GatewayResponseView login = view(api.login(loginRequest("alice", "correct-password-123")));
        assertThat(login.status()).isEqualTo(200);
        String token = new com.fasterxml.jackson.databind.ObjectMapper().readTree(login.body()).get("access_token").asText();
        LocalJwtService.TokenClaims claims = jwt.verify(token);
        assertThat(sessions.find(claims.jti())).contains(new SessionRecord(
                claims.jti(), "user-1", claims.issuedAt(), claims.expiresAt(), null));

        GatewayRequest logout = bearer(token);
        assertThat(api.logout(logout).status()).isEqualTo(204);
        assertThat(api.logout(logout).status()).isEqualTo(204);

        AuthService auth = new AuthService(jwt, apiTokens(), sessions, identities());
        assertThatThrownBy(() -> auth.authenticate(logout))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("revoked or expired");
    }

    private static GatewayResponseView view(icu.funkye.clever.routing.GatewayResponse response) {
        return new GatewayResponseView(response.status(), new String(response.body(), java.nio.charset.StandardCharsets.UTF_8));
    }

    private static GatewayRequest bearer(String token) {
        return new GatewayRequest("POST", "/auth/logout", null,
                Map.of("authorization", List.of("Bearer " + token)), new byte[0], null);
    }

    private static GatewayRequest loginRequest(String username, String password) {
        String body = "{\\"username\\":\\"" + username + "\\",\\"password\\":\\"" + password + "\\"}";
        return new GatewayRequest("POST", "/auth/login", null,
                Map.of("content-type", List.of("application/json")),
                body.getBytes(java.nio.charset.StandardCharsets.UTF_8), null);
    }

    private static IdentityStore identities() {
        return (IdentityStore) Proxy.newProxyInstance(IdentityStore.class.getClassLoader(), new Class<?>[]{IdentityStore.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("resolveSessionPrincipal")) {
                        return new Principal((String) args[0], CredentialType.SESSION, Set.of("tools.read"), null, false);
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private static IdentityStore loginIdentity(UserRecord user) {
        return (IdentityStore) Proxy.newProxyInstance(IdentityStore.class.getClassLoader(), new Class<?>[]{IdentityStore.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("findUserByLogin")) return Optional.of(user);
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private static ApiTokenStore apiTokens() {
        return (ApiTokenStore) Proxy.newProxyInstance(ApiTokenStore.class.getClassLoader(), new Class<?>[]{ApiTokenStore.class},
                (proxy, method, args) -> { throw new UnsupportedOperationException(method.getName()); });
    }

    private static UserRecord user() {
        char[] password = "correct-password-123".toCharArray();
        try {
            return new UserRecord("user-1", "alice", null, null, PasswordHasher.hash(password), true, false, 1, 1, 0);
        } finally {
            java.util.Arrays.fill(password, '\\0');
        }
    }

    private static final class InMemorySessionStore implements SessionStore {
        private final Map<String, SessionRecord> values = new HashMap<>();
        @Override public synchronized SessionRecord create(SessionRecord record) { values.put(record.jti(), record); return record; }
        @Override public synchronized Optional<SessionRecord> find(String jti) { return Optional.ofNullable(values.get(jti)); }
        @Override public synchronized boolean revoke(String jti, String subject, long revokedAt) {
            SessionRecord record = values.get(jti);
            if (record == null || record.revoked() || !record.subject().equals(subject)) return false;
            values.put(jti, new SessionRecord(record.jti(), record.subject(), record.issuedAt(), record.expiresAt(), revokedAt));
            return true;
        }
    }

    private static final class NoopLoginProtectionStore implements LoginProtectionStore {
        @Override public boolean isLocked(String userId, long nowEpochMillis) { return false; }
        @Override public LoginFailure recordFailure(String userId, long nowEpochMillis, int maxFailedAttempts, long lockoutMillis) {
            return new LoginFailure(1, 0); }
        @Override public boolean acceptSuccess(String userId, long nowEpochMillis) { return true; }
    }

    private record GatewayResponseView(int status, String body) {}
}
''')

# Real-engine portability: exercise auth migration and JDBC create/find/revoke on both MySQL and PostgreSQL.
p = ROOT / 'core/src/test/java/icu/funkye/clever/persistence/JdbcCrossDatabaseIntegrationTest.java'
s = p.read_text()
s = s.replace('''import icu.funkye.clever.oauth.RegisteredOAuthClient;\nimport icu.funkye.clever.persistence.jdbc.JdbcGatewayOAuthStore;\n''', '''import icu.funkye.clever.oauth.RegisteredOAuthClient;\nimport icu.funkye.clever.auth.SessionRecord;\nimport icu.funkye.clever.persistence.jdbc.JdbcGatewayOAuthStore;\nimport icu.funkye.clever.persistence.jdbc.JdbcSessionStore;\n''', 1)
needle = '''            try (PreparedStatement gateway = connection.prepareStatement("""\n'''
exercise = '''            JdbcSessionStore sessionStore = new JdbcSessionStore(dataSource);\n            SessionRecord portableSession = new SessionRecord("portable-session-" + suffix, userId, 1_000, 10_000, null);\n            assertThat(sessionStore.create(portableSession)).isEqualTo(portableSession);\n            assertThat(sessionStore.find(portableSession.jti())).contains(portableSession);\n            assertThat(sessionStore.revoke(portableSession.jti(), userId, 1_100)).isTrue();\n            assertThat(sessionStore.revoke(portableSession.jti(), userId, 1_101)).isFalse();\n            assertThat(sessionStore.find(portableSession.jti())).get()\n                    .extracting(SessionRecord::revokedAt).isEqualTo(1_100L);\n\n'''
if needle not in s:
    raise SystemExit('Cross-db session insertion point changed')
s = s.replace(needle, exercise + needle, 1)
p.write_text(s)

print('implemented JDBC-backed revocable interactive sessions and logout')
