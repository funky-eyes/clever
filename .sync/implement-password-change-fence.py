from pathlib import Path

BASE = Path('.')


def write(path, content):
    p = BASE / path
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(content, encoding='utf-8')


def replace_once(path, old, new):
    p = BASE / path
    text = p.read_text(encoding='utf-8')
    count = text.count(old)
    if count != 1:
        raise SystemExit(f'expected exactly one anchor in {path}, got {count}: {old[:100]!r}')
    p.write_text(text.replace(old, new, 1), encoding='utf-8')

write('core/src/main/java/icu/funkye/clever/auth/LocalCredentialStore.java', '''package icu.funkye.clever.auth;

/**
 * Atomic authority for local-password mutation and the session fence coupled to that credential.
 * Implementations must serialize against session publication for the same user across Clever replicas.
 */
public interface LocalCredentialStore {
    /**
     * Changes the password only if the user still has the exact version/hash that was verified by the caller,
     * increments the user version, revokes all current local sessions, and clears login failures atomically.
     * Returns false when the verified credential snapshot became stale before commit.
     */
    boolean changePasswordAndRevokeSessions(
            String userId,
            long expectedUserVersion,
            String expectedPasswordHash,
            String newPasswordHash,
            long updatedAtEpochMillis,
            long revokedAtEpochSeconds) throws Exception;
}
''')

write('core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCredentialStore.java', '''package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.LocalCredentialStore;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import javax.sql.DataSource;

/** JDBC transaction that couples local credential rotation to authoritative session invalidation. */
public final class JdbcLocalCredentialStore implements LocalCredentialStore {
    private final DataSource dataSource;

    public JdbcLocalCredentialStore(DataSource dataSource) {
        if (dataSource == null) throw new IllegalArgumentException("dataSource is required");
        this.dataSource = dataSource;
    }

    @Override
    public boolean changePasswordAndRevokeSessions(
            String userId, long expectedUserVersion, String expectedPasswordHash, String newPasswordHash,
            long updatedAtEpochMillis, long revokedAtEpochSeconds) throws Exception {
        if (userId == null || userId.isBlank()) throw new IllegalArgumentException("userId is required");
        if (expectedUserVersion < 0) throw new IllegalArgumentException("expectedUserVersion must be non-negative");
        if (expectedPasswordHash == null || expectedPasswordHash.isBlank()) {
            throw new IllegalArgumentException("expectedPasswordHash is required");
        }
        if (newPasswordHash == null || newPasswordHash.isBlank()) {
            throw new IllegalArgumentException("newPasswordHash is required");
        }
        if (updatedAtEpochMillis <= 0 || revokedAtEpochSeconds <= 0) {
            throw new IllegalArgumentException("credential mutation timestamps must be positive");
        }
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                String currentHash;
                long currentVersion;
                try (PreparedStatement lock = connection.prepareStatement(
                        "SELECT password_hash,version FROM clever_user WHERE id=? FOR UPDATE")) {
                    lock.setString(1, userId);
                    try (ResultSet rs = lock.executeQuery()) {
                        if (!rs.next()) {
                            connection.rollback();
                            return false;
                        }
                        currentHash = rs.getString("password_hash");
                        currentVersion = rs.getLong("version");
                    }
                }
                if (currentVersion != expectedUserVersion || !expectedPasswordHash.equals(currentHash)) {
                    connection.rollback();
                    return false;
                }
                try (PreparedStatement update = connection.prepareStatement("""
                        UPDATE clever_user SET password_hash=?,updated_at=?,version=version+1
                        WHERE id=? AND version=? AND password_hash=?
                        """)) {
                    update.setString(1, newPasswordHash);
                    update.setLong(2, updatedAtEpochMillis);
                    update.setString(3, userId);
                    update.setLong(4, expectedUserVersion);
                    update.setString(5, expectedPasswordHash);
                    if (update.executeUpdate() != 1) {
                        connection.rollback();
                        return false;
                    }
                }
                try (PreparedStatement revoke = connection.prepareStatement(
                        "UPDATE clever_session_token SET revoked_at=? WHERE user_id=? AND revoked_at=0")) {
                    revoke.setLong(1, revokedAtEpochSeconds);
                    revoke.setString(2, userId);
                    revoke.executeUpdate();
                }
                try (PreparedStatement clearFailures = connection.prepareStatement(
                        "DELETE FROM clever_login_failure WHERE user_id=?")) {
                    clearFailures.setString(1, userId);
                    clearFailures.executeUpdate();
                }
                connection.commit();
                return true;
            } catch (Exception e) {
                try { connection.rollback(); } catch (Exception ignored) { }
                throw e;
            }
        }
    }
}
''')

write('core/src/main/java/icu/funkye/clever/auth/SessionTokenStore.java', '''package icu.funkye.clever.auth;

import java.util.Optional;

/** Durable session JTI catalog. Implementations must be safe across multiple Clever replicas. */
public interface SessionTokenStore {
    /**
     * Publishes a session only while the user's current durable version still equals the password-verified version.
     * Implementations must serialize this check and insert against password mutation for the same user.
     */
    boolean createForUserVersion(SessionTokenRecord record, long expectedUserVersion) throws Exception;
    Optional<SessionTokenRecord> find(String jti) throws Exception;
    boolean revoke(String jti, String userId, long revokedAt) throws Exception;
    int revokeAllForUser(String userId, long revokedAt) throws Exception;
    int deleteExpiredBefore(long nowEpochSeconds, int limit) throws Exception;
}
''')

write('core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcSessionTokenStore.java', '''package icu.funkye.clever.persistence.jdbc;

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
    public boolean createForUserVersion(SessionTokenRecord record, long expectedUserVersion) throws Exception {
        if (record == null) throw new IllegalArgumentException("record is required");
        if (expectedUserVersion < 0) throw new IllegalArgumentException("expectedUserVersion must be non-negative");
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                long currentVersion;
                try (PreparedStatement lock = connection.prepareStatement(
                        "SELECT version FROM clever_user WHERE id=? FOR UPDATE")) {
                    lock.setString(1, record.userId());
                    try (ResultSet rs = lock.executeQuery()) {
                        if (!rs.next()) {
                            connection.rollback();
                            return false;
                        }
                        currentVersion = rs.getLong(1);
                    }
                }
                if (currentVersion != expectedUserVersion) {
                    connection.rollback();
                    return false;
                }
                try (PreparedStatement statement = connection.prepareStatement("""
                        INSERT INTO clever_session_token(jti,user_id,issued_at,expires_at,revoked_at,created_at)
                        VALUES (?,?,?,?,?,?)
                        """)) {
                    statement.setString(1, record.jti());
                    statement.setString(2, record.userId());
                    statement.setLong(3, record.issuedAt());
                    statement.setLong(4, record.expiresAt());
                    statement.setLong(5, record.revokedAt());
                    statement.setLong(6, record.issuedAt());
                    if (statement.executeUpdate() != 1) {
                        throw new IllegalStateException("session token insert did not affect one row");
                    }
                }
                connection.commit();
                return true;
            } catch (Exception e) {
                try { connection.rollback(); } catch (Exception ignored) { }
                throw e;
            }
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

write('core/src/main/java/icu/funkye/clever/auth/SessionTokenService.java', '''package icu.funkye.clever.auth;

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

    /**
     * Sign first, then publish the exact signed JTI only while the password-verified user version is still current.
     * The JWT is returned only after that fenced catalog write commits.
     */
    public IssuedSession issue(LocalJwtService jwt, String subject, Set<String> narrowedTeams,
                               long expectedUserVersion, long issuedAt, long expiresAt) throws Exception {
        if (expectedUserVersion < 0) throw new IllegalArgumentException("expectedUserVersion must be non-negative");
        String token = jwt.issueSessionToken(subject, narrowedTeams, issuedAt, expiresAt);
        LocalJwtService.TokenClaims claims = jwt.verify(token);
        if (!"session".equals(claims.tokenUse()) || !subject.equals(claims.subject())
                || claims.issuedAt() != issuedAt || claims.expiresAt() != expiresAt) {
            throw new IllegalStateException("locally issued session JWT did not round-trip exactly");
        }
        SessionTokenRecord record = new SessionTokenRecord(
                claims.jti(), claims.subject(), claims.issuedAt(), claims.expiresAt(), 0);
        if (!store.createForUserVersion(record, expectedUserVersion)) {
            throw new AuthenticationException("Credential changed during session issuance");
        }
        try {
            store.deleteExpiredBefore(epochSeconds.getAsLong(), PRUNE_BATCH);
        } catch (Exception e) {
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
        if (!record.jti().equals(claims.jti())
                || !record.userId().equals(claims.subject())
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

replace_once('core/src/main/java/icu/funkye/clever/auth/AuthApi.java',
'''            SessionTokenService.IssuedSession issued = sessions.issue(jwt, user.id(), null, nowSeconds, expires);
''',
'''            SessionTokenService.IssuedSession issued;
            try {
                issued = sessions.issue(jwt, user.id(), null, user.version(), nowSeconds, expires);
            } catch (AuthenticationException staleCredential) {
                // A concurrent password change/reset won the user-version fence after PBKDF2 completed.
                return invalidCredentials(startedNanos);
            }
''')

write('core/src/main/java/icu/funkye/clever/auth/PasswordApi.java', '''package icu.funkye.clever.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

/** Self-service local password rotation with cross-replica session invalidation. */
public final class PasswordApi {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, String> NO_STORE_JSON = Map.of(
            "content-type", "application/json; charset=utf-8",
            "cache-control", "no-store",
            "pragma", "no-cache");

    private final AuthService auth;
    private final IdentityStore identities;
    private final LocalCredentialStore credentials;
    private final LoginProtectionStore loginProtection;
    private final LoginProtectionSettings loginSettings;
    private final LongSupplier epochMillis;
    private final LongSupplier nanoTime;
    private final LongConsumer parkNanos;

    public PasswordApi(AuthService auth, IdentityStore identities, LocalCredentialStore credentials,
                       LoginProtectionStore loginProtection, LoginProtectionSettings loginSettings) {
        this(auth, identities, credentials, loginProtection, loginSettings,
                System::currentTimeMillis, System::nanoTime, LockSupport::parkNanos);
    }

    PasswordApi(AuthService auth, IdentityStore identities, LocalCredentialStore credentials,
                LoginProtectionStore loginProtection, LoginProtectionSettings loginSettings,
                LongSupplier epochMillis, LongSupplier nanoTime, LongConsumer parkNanos) {
        this.auth = Objects.requireNonNull(auth, "auth");
        this.identities = Objects.requireNonNull(identities, "identities");
        this.credentials = Objects.requireNonNull(credentials, "credentials");
        this.loginProtection = Objects.requireNonNull(loginProtection, "loginProtection");
        this.loginSettings = Objects.requireNonNull(loginSettings, "loginSettings");
        this.epochMillis = Objects.requireNonNull(epochMillis, "epochMillis");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
        this.parkNanos = Objects.requireNonNull(parkNanos, "parkNanos");
    }

    public void register(Router router) {
        router.post("/users/me/change-password", this::changePassword);
    }

    GatewayResponse changePassword(GatewayRequest request) {
        long startedNanos = nanoTime.getAsLong();
        char[] current = null;
        char[] replacement = null;
        char[] confirmation = null;
        try {
            Principal principal = auth.authenticate(request);
            if (principal.credentialType() != CredentialType.SESSION) {
                return error(403, "Local interactive session required");
            }
            UserRecord user = identities.findUserById(principal.subject()).orElse(null);
            if (user == null || !user.enabled()) return unauthorized("Invalid session");
            if (user.passwordHash() == null || user.passwordHash().isBlank()) {
                return error(409, "Local password is not available for this account");
            }

            PasswordChange body = body(request);
            current = body.currentPassword().toCharArray();
            replacement = body.newPassword().toCharArray();
            confirmation = body.confirmPassword().toCharArray();
            if (!Arrays.equals(replacement, confirmation)) {
                return error(400, "new_password and confirm_password must match");
            }
            if (Arrays.equals(current, replacement)) {
                return error(400, "New password must differ from current password");
            }

            long lockNow = epochMillis.getAsLong();
            if (loginProtection.isLocked(user.id(), lockNow)) {
                PasswordHasher.consumeVerificationWork(current);
                return invalidCurrentPassword(startedNanos);
            }
            if (!PasswordHasher.verify(current, user.passwordHash())) {
                long failureNow = epochMillis.getAsLong();
                loginProtection.recordFailure(user.id(), failureNow, loginSettings.maxFailedAttempts(),
                        loginSettings.lockout().toMillis());
                return invalidCurrentPassword(startedNanos);
            }

            String newHash = PasswordHasher.hash(replacement);
            long commitNowMillis = epochMillis.getAsLong();
            long revokedAtSeconds = Math.max(1L, Math.floorDiv(commitNowMillis, 1_000L));
            boolean changed = credentials.changePasswordAndRevokeSessions(
                    user.id(), user.version(), user.passwordHash(), newHash, commitNowMillis, revokedAtSeconds);
            if (!changed) return error(409, "Credential changed concurrently; authenticate again");
            return new GatewayResponse(204, Map.of("cache-control", "no-store", "pragma", "no-cache"), new byte[0]);
        } catch (AuthenticationException e) {
            return unauthorized("Invalid session");
        } catch (IllegalArgumentException e) {
            return error(400, e.getMessage());
        } catch (Exception e) {
            return error(500, "Credential service unavailable");
        } finally {
            if (current != null) Arrays.fill(current, '\\0');
            if (replacement != null) Arrays.fill(replacement, '\\0');
            if (confirmation != null) Arrays.fill(confirmation, '\\0');
        }
    }

    private GatewayResponse invalidCurrentPassword(long startedNanos) {
        enforceMinimumFailureDuration(startedNanos);
        return unauthorized("Invalid current password");
    }

    private void enforceMinimumFailureDuration(long startedNanos) {
        long floor = loginSettings.minimumFailureDuration().toNanos();
        if (floor <= 0) return;
        while (true) {
            long elapsed = nanoTime.getAsLong() - startedNanos;
            long remaining = floor - Math.max(0L, elapsed);
            if (remaining <= 0) return;
            parkNanos.accept(remaining);
            if (Thread.currentThread().isInterrupted()) return;
        }
    }

    private static PasswordChange body(GatewayRequest request) throws Exception {
        JsonNode node = JSON.readTree(request.body());
        if (node == null || !node.isObject()) throw new IllegalArgumentException("JSON body required");
        String current = text(node, "current_password");
        String replacement = text(node, "new_password");
        String confirmation = text(node, "confirm_password");
        if (current == null || replacement == null || confirmation == null) {
            throw new IllegalArgumentException("current_password, new_password and confirm_password are required");
        }
        return new PasswordChange(current, replacement, confirmation);
    }

    private static String text(JsonNode node, String name) {
        JsonNode value = node.get(name);
        return value != null && value.isTextual() && !value.asText().isEmpty() ? value.asText() : null;
    }

    private static GatewayResponse unauthorized(String message) {
        return new GatewayResponse(401, Map.of(
                "content-type", "application/json; charset=utf-8",
                "cache-control", "no-store",
                "pragma", "no-cache",
                "www-authenticate", "Bearer realm=\\"clever\\""), errorBytes(message));
    }

    private static GatewayResponse error(int status, String message) {
        return new GatewayResponse(status, NO_STORE_JSON, errorBytes(message));
    }

    private static byte[] errorBytes(String message) {
        return JSON.createObjectNode().put("detail", message).toString().getBytes(StandardCharsets.UTF_8);
    }

    private record PasswordChange(String currentPassword, String newPassword, String confirmPassword) { }
}
''')

replace_once('core/src/main/java/icu/funkye/clever/persistence/AuthJdbcModule.java',
'''import icu.funkye.clever.auth.LoginProtectionStore;
import icu.funkye.clever.auth.SessionTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcLoginProtectionStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
''',
'''import icu.funkye.clever.auth.LocalCredentialStore;
import icu.funkye.clever.auth.LoginProtectionStore;
import icu.funkye.clever.auth.SessionTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcLocalCredentialStore;
import icu.funkye.clever.persistence.jdbc.JdbcLoginProtectionStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
''')
replace_once('core/src/main/java/icu/funkye/clever/persistence/AuthJdbcModule.java',
'''        stores.add(LoginProtectionStore.class, new JdbcLoginProtectionStore(context.dataSource()));
        stores.add(SessionTokenStore.class, new JdbcSessionTokenStore(context.dataSource()));
''',
'''        stores.add(LoginProtectionStore.class, new JdbcLoginProtectionStore(context.dataSource()));
        stores.add(SessionTokenStore.class, new JdbcSessionTokenStore(context.dataSource()));
        stores.add(LocalCredentialStore.class, new JdbcLocalCredentialStore(context.dataSource()));
''')

replace_once('core/src/main/java/icu/funkye/clever/CleverApplication.java',
'''import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.PasswordHasher;
''',
'''import icu.funkye.clever.auth.LocalCredentialStore;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.PasswordApi;
import icu.funkye.clever.auth.PasswordHasher;
''')
replace_once('core/src/main/java/icu/funkye/clever/CleverApplication.java',
'''        SessionTokenService sessions = new SessionTokenService(stores.require(SessionTokenStore.class));
''',
'''        SessionTokenService sessions = new SessionTokenService(stores.require(SessionTokenStore.class));
        LocalCredentialStore localCredentials = stores.require(LocalCredentialStore.class);
''')
replace_once('core/src/main/java/icu/funkye/clever/CleverApplication.java',
'''        new AuthApi(identities, jwt, config, loginProtection, loginProtectionSettings, sessions).register(router);
''',
'''        new AuthApi(identities, jwt, config, loginProtection, loginProtectionSettings, sessions).register(router);
        new PasswordApi(auth, identities, localCredentials, loginProtection, loginProtectionSettings).register(router);
''')

# Update the known in-memory session stores. All production session publication is now version-fenced.
for path in [
    'core/src/test/java/icu/funkye/clever/auth/AuthApiLoginProtectionTest.java',
    'core/src/test/java/icu/funkye/clever/auth/AuthApiSessionLogoutTest.java',
    'core/src/test/java/icu/funkye/clever/mcpapps/TestAuthFactory.java',
]:
    p = BASE / path
    text = p.read_text(encoding='utf-8')
    text = text.replace('@Override public synchronized void create(SessionTokenRecord record) { records.put(record.jti(), record); }',
                        '@Override public synchronized boolean createForUserVersion(SessionTokenRecord record, long expectedUserVersion) { records.put(record.jti(), record); return expectedUserVersion == 0; }')
    text = text.replace('@Override public void create(SessionTokenRecord record) { throw new IllegalStateException("catalog unavailable"); }',
                        '@Override public boolean createForUserVersion(SessionTokenRecord record, long expectedUserVersion) { throw new IllegalStateException("catalog unavailable"); }')
    text = text.replace('@Override public void create(SessionTokenRecord record) { throw new UnsupportedOperationException(); }',
                        '@Override public boolean createForUserVersion(SessionTokenRecord record, long expectedUserVersion) { throw new UnsupportedOperationException(); }')
    p.write_text(text, encoding='utf-8')

# Session service tests: pass the version fence and exercise a stale credential snapshot explicitly.
p = BASE / 'core/src/test/java/icu/funkye/clever/auth/SessionTokenServiceTest.java'
text = p.read_text(encoding='utf-8')
text = text.replace('service.issue(jwt, "user-1", Set.of("team-a"),\n                base, base + 3600)',
                    'service.issue(jwt, "user-1", Set.of("team-a"), 0,\n                base, base + 3600)')
text = text.replace('replicaA.issue(jwt, "user-1", Set.of(), base, base + 1_000)',
                    'replicaA.issue(jwt, "user-1", Set.of(), 0, base, base + 1_000)')
text = text.replace('service.issue(jwt, "user-1", Set.of(), base, base + 1_000)',
                    'service.issue(jwt, "user-1", Set.of(), 0, base, base + 1_000)')
text = text.replace('store.create(new SessionTokenRecord(', 'store.createForUserVersion(new SessionTokenRecord(')
text = text.replace(', 0));\n        assertThatThrownBy(() -> service.requireActive(claims))', ', 0), 0);\n        assertThatThrownBy(() -> service.requireActive(claims))', 1)
# The revoke-all fixture has three direct writes.
text = text.replace('store.createForUserVersion(new SessionTokenRecord("one", "user-1", 19_000, 21_000, 0));',
                    'store.createForUserVersion(new SessionTokenRecord("one", "user-1", 19_000, 21_000, 0), 0);')
text = text.replace('store.createForUserVersion(new SessionTokenRecord("two", "user-1", 19_000, 21_000, 0));',
                    'store.createForUserVersion(new SessionTokenRecord("two", "user-1", 19_000, 21_000, 0), 0);')
text = text.replace('store.createForUserVersion(new SessionTokenRecord("three", "user-2", 19_000, 21_000, 0));',
                    'store.createForUserVersion(new SessionTokenRecord("three", "user-2", 19_000, 21_000, 0), 0);')
text = text.replace('@Override public synchronized void create(SessionTokenRecord record) { records.put(record.jti(), record); }',
                    '@Override public synchronized boolean createForUserVersion(SessionTokenRecord record, long expectedUserVersion) { records.put(record.jti(), record); return expectedUserVersion == 0; }')
text = text.replace('@Override public void create(SessionTokenRecord record) { throw new IllegalStateException("catalog unavailable"); }',
                    '@Override public boolean createForUserVersion(SessionTokenRecord record, long expectedUserVersion) { throw new IllegalStateException("catalog unavailable"); }')
anchor = '''    @Test
    void revokeAllProvidesPasswordResetFoundation() throws Exception {
'''
insert = '''    @Test
    void stalePasswordVerifiedUserVersionCannotPublishSession() {
        MemoryStore store = new MemoryStore();
        long base = java.time.Instant.now().getEpochSecond();
        SessionTokenService service = new SessionTokenService(new SessionTokenStore() {
            @Override public boolean createForUserVersion(SessionTokenRecord record, long expectedUserVersion) {
                return false;
            }
            @Override public Optional<SessionTokenRecord> find(String jti) { return Optional.empty(); }
            @Override public boolean revoke(String jti, String userId, long revokedAt) { return false; }
            @Override public int revokeAllForUser(String userId, long revokedAt) { return 0; }
            @Override public int deleteExpiredBefore(long nowEpochSeconds, int limit) { return 0; }
        }, () -> base);
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        assertThatThrownBy(() -> service.issue(jwt, "user-1", Set.of(), 7, base, base + 1000))
                .isInstanceOf(AuthenticationException.class);
    }

    @Test
    void revokeAllProvidesPasswordResetFoundation() throws Exception {
'''
if anchor not in text:
    raise SystemExit('SessionTokenServiceTest anchor missing')
text = text.replace(anchor, insert, 1)
p.write_text(text, encoding='utf-8')

write('core/src/test/java/icu/funkye/clever/persistence/JdbcSessionTokenStoreTest.java', '''package icu.funkye.clever.persistence;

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
    void createFindRevokeAndUserVersionFenceAreExact() throws Exception {
        Fixture f = fixture();
        SessionTokenRecord record = new SessionTokenRecord("jti-one", f.userId, 1_000, 2_000, 0);
        assertThat(f.store.createForUserVersion(record, 0)).isTrue();
        assertThat(f.store.find("jti-one")).contains(record);
        assertThat(f.store.revoke("jti-one", "other-user", 1_500)).isFalse();
        assertThat(f.store.revoke("jti-one", f.userId, 1_500)).isTrue();
        assertThat(f.store.revoke("jti-one", f.userId, 1_501)).isFalse();
        assertThat(f.store.find("jti-one")).get().extracting(SessionTokenRecord::revokedAt).isEqualTo(1_500L);

        try (Connection c = f.dataSource.getConnection(); Statement s = c.createStatement()) {
            assertThat(s.executeUpdate("UPDATE clever_user SET version=1 WHERE id='" + f.userId + "' AND version=0")).isEqualTo(1);
        }
        assertThat(f.store.createForUserVersion(
                new SessionTokenRecord("stale", f.userId, 1_600, 2_100, 0), 0)).isFalse();
        assertThat(f.store.find("stale")).isEmpty();
        assertThat(f.store.createForUserVersion(
                new SessionTokenRecord("fresh", f.userId, 1_600, 2_100, 0), 1)).isTrue();
    }

    @Test
    void revokeAllAndBoundedExpiryCleanupDoNotTouchOtherUsersOrLiveSessions() throws Exception {
        Fixture f = fixture();
        String otherUser = insertUser(f.dataSource, "other");
        assertThat(f.store.createForUserVersion(new SessionTokenRecord("old-a", f.userId, 100, 200, 0), 0)).isTrue();
        assertThat(f.store.createForUserVersion(new SessionTokenRecord("old-b", f.userId, 100, 200, 0), 0)).isTrue();
        assertThat(f.store.createForUserVersion(new SessionTokenRecord("live-a", f.userId, 100, 5_000, 0), 0)).isTrue();
        assertThat(f.store.createForUserVersion(new SessionTokenRecord("live-b", otherUser, 100, 5_000, 0), 0)).isTrue();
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

write('core/src/test/java/icu/funkye/clever/persistence/JdbcLocalCredentialStoreTest.java', '''package icu.funkye.clever.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import icu.funkye.clever.auth.PasswordHasher;
import icu.funkye.clever.auth.SessionTokenRecord;
import icu.funkye.clever.persistence.jdbc.JdbcLocalCredentialStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class JdbcLocalCredentialStoreTest {
    @Test
    void changePasswordUpdatesVersionRevokesSessionsAndClearsLoginFailuresAtomically() throws Exception {
        Fixture f = fixture();
        JdbcSessionTokenStore sessions = new JdbcSessionTokenStore(f.dataSource);
        assertThat(sessions.createForUserVersion(new SessionTokenRecord("s1", f.userId, 10, 1000, 0), 0)).isTrue();
        assertThat(sessions.createForUserVersion(new SessionTokenRecord("s2", f.userId, 10, 1000, 0), 0)).isTrue();
        try (Connection c = f.dataSource.getConnection(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO clever_login_failure(user_id,failed_count,locked_until,updated_at) VALUES ('"
                    + f.userId + "',3,999999,1)");
        }
        String replacement = hash("replacement-password-456");
        JdbcLocalCredentialStore credentials = new JdbcLocalCredentialStore(f.dataSource);
        assertThat(credentials.changePasswordAndRevokeSessions(
                f.userId, 0, f.oldHash, replacement, 2_000, 2)).isTrue();
        try (Connection c = f.dataSource.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT password_hash,version,updated_at FROM clever_user WHERE id='" + f.userId + "'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo(replacement);
            assertThat(rs.getLong(2)).isEqualTo(1);
            assertThat(rs.getLong(3)).isEqualTo(2_000);
        }
        assertThat(sessions.find("s1")).get().extracting(SessionTokenRecord::revokedAt).isEqualTo(2L);
        assertThat(sessions.find("s2")).get().extracting(SessionTokenRecord::revokedAt).isEqualTo(2L);
        try (Connection c = f.dataSource.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM clever_login_failure WHERE user_id='" + f.userId + "'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isZero();
        }
    }

    @Test
    void staleCredentialSnapshotDoesNotMutatePasswordOrSessions() throws Exception {
        Fixture f = fixture();
        JdbcSessionTokenStore sessions = new JdbcSessionTokenStore(f.dataSource);
        assertThat(sessions.createForUserVersion(new SessionTokenRecord("s1", f.userId, 10, 1000, 0), 0)).isTrue();
        JdbcLocalCredentialStore credentials = new JdbcLocalCredentialStore(f.dataSource);
        assertThat(credentials.changePasswordAndRevokeSessions(
                f.userId, 1, f.oldHash, hash("replacement-password-456"), 2_000, 2)).isFalse();
        assertThat(sessions.find("s1")).get().extracting(SessionTokenRecord::revoked).isEqualTo(false);
        assertThat(userState(f.dataSource, f.userId)).isEqualTo(f.oldHash + "|0");
    }

    @Test
    void downstreamSessionFailureRollsBackPasswordMutation() throws Exception {
        Fixture f = fixture();
        try (Connection c = f.dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("DROP TABLE clever_session_token");
        }
        JdbcLocalCredentialStore credentials = new JdbcLocalCredentialStore(f.dataSource);
        assertThatThrownBy(() -> credentials.changePasswordAndRevokeSessions(
                f.userId, 0, f.oldHash, hash("replacement-password-456"), 2_000, 2))
                .isInstanceOf(SQLException.class);
        assertThat(userState(f.dataSource, f.userId)).isEqualTo(f.oldHash + "|0");
    }

    private static Fixture fixture() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:credential_" + suffix + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2, List.of(new AuthJdbcModule())).migrate();
        String id = UUID.randomUUID().toString();
        String oldHash = hash("correct-password-123");
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) "
                    + "VALUES ('" + id + "','alice-" + id.substring(0, 8) + "',NULL,NULL,'" + oldHash + "',TRUE,FALSE,1,1,0)");
        }
        return new Fixture(ds, id, oldHash);
    }

    private static String hash(String raw) {
        char[] chars = raw.toCharArray();
        try { return PasswordHasher.hash(chars); }
        finally { java.util.Arrays.fill(chars, '\\0'); }
    }

    private static String userState(DataSource ds, String id) throws Exception {
        try (Connection c = ds.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT password_hash,version FROM clever_user WHERE id='" + id + "'")) {
            if (!rs.next()) throw new AssertionError("missing user");
            return rs.getString(1) + "|" + rs.getLong(2);
        }
    }

    private record Fixture(DataSource dataSource, String userId, String oldHash) { }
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

write('core/src/test/java/icu/funkye/clever/auth/PasswordApiE2ETest.java', '''package icu.funkye.clever.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.AuthJdbcModule;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLocalCredentialStore;
import icu.funkye.clever.persistence.jdbc.JdbcLoginProtectionStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class PasswordApiE2ETest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String JWT_SECRET = "password-change-e2e-secret-password-change-123";
    private static final String OLD = "correct-password-123";
    private static final String NEXT = "replacement-password-456";

    @Test
    void passwordChangeRevokesCurrentSessionAndRotatesLoginCredential() throws Exception {
        Fixture f = fixture();
        GatewayResponse login = f.login.login(loginRequest(OLD));
        assertThat(login.status()).isEqualTo(200);
        String token = JSON.readTree(login.body()).path("access_token").asText();
        GatewayRequest bearer = bearerRequest(token);
        assertThat(f.auth.authenticate(bearer).credentialType()).isEqualTo(CredentialType.SESSION);

        GatewayResponse changed = f.passwords.changePassword(changeRequest(token, OLD, NEXT, NEXT));
        assertThat(changed.status()).isEqualTo(204);
        assertThat(changed.headers()).containsEntry("cache-control", "no-store").containsEntry("pragma", "no-cache");
        assertThatThrownBy(() -> f.auth.authenticate(bearer)).isInstanceOf(AuthenticationException.class);
        assertThat(f.login.login(loginRequest(OLD)).status()).isEqualTo(401);
        assertThat(f.login.login(loginRequest(NEXT)).status()).isEqualTo(200);
        assertThat(f.identities.findUserById(f.user.id())).get().extracting(UserRecord::version).isEqualTo(1L);
    }

    @Test
    void wrongCurrentPasswordUsesLoginFailureThrottleAndDoesNotChangeCredential() throws Exception {
        Fixture f = fixture();
        String token = JSON.readTree(f.login.login(loginRequest(OLD)).body()).path("access_token").asText();
        GatewayResponse wrong = f.passwords.changePassword(changeRequest(token, "wrong-password-123", NEXT, NEXT));
        assertThat(wrong.status()).isEqualTo(401);
        assertThat(new String(wrong.body(), StandardCharsets.UTF_8)).contains("Invalid current password");
        assertThat(f.login.login(loginRequest(OLD)).status()).isEqualTo(200);
        assertThat(f.login.login(loginRequest(NEXT)).status()).isEqualTo(401);
        assertThat(f.identities.findUserById(f.user.id())).get().extracting(UserRecord::version).isEqualTo(0L);
    }

    private static Fixture fixture() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:password_api_" + suffix + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2, List.of(new AuthJdbcModule())).migrate();
        JdbcIdentityStore identities = new JdbcIdentityStore(ds);
        identities.ensureBuiltInRoles();
        UserRecord user = identities.createUser("alice-" + suffix.substring(0, 8), null, "Alice", hash(OLD), false, List.of());
        JdbcSessionTokenStore sessionStore = new JdbcSessionTokenStore(ds);
        SessionTokenService sessions = new SessionTokenService(sessionStore);
        JdbcLoginProtectionStore protection = new JdbcLoginProtectionStore(ds);
        LoginProtectionSettings settings = new LoginProtectionSettings(10, Duration.ofSeconds(60), Duration.ZERO);
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        AuthService auth = new AuthService(CleverConfig.fromSystem(), jwt, new EmptyApiTokenStore(), identities, sessions);
        AuthApi login = new AuthApi(identities, jwt, 3600, protection, settings, sessions,
                System::currentTimeMillis, System::nanoTime, ignored -> { });
        PasswordApi passwords = new PasswordApi(auth, identities, new JdbcLocalCredentialStore(ds), protection, settings,
                System::currentTimeMillis, System::nanoTime, ignored -> { });
        return new Fixture(identities, user, auth, login, passwords);
    }

    private static String hash(String raw) {
        char[] chars = raw.toCharArray();
        try { return PasswordHasher.hash(chars); }
        finally { java.util.Arrays.fill(chars, '\\0'); }
    }

    private static GatewayRequest loginRequest(String password) {
        String json = "{\\"username\\":\\"alice-placeholder\\",\\"password\\":\\"" + password + "\\"}";
        throw new UnsupportedOperationException(json);
    }

    private static GatewayRequest loginRequest(String username, String password) {
        String json = "{\\"username\\":\\"" + username + "\\",\\"password\\":\\"" + password + "\\"}";
        return new GatewayRequest("POST", "/auth/login", null, Map.of("content-type", List.of("application/json")),
                json.getBytes(StandardCharsets.UTF_8), null);
    }

    private static GatewayRequest changeRequest(String token, String current, String replacement, String confirmation) {
        String json = "{\\"current_password\\":\\"" + current + "\\",\\"new_password\\":\\"" + replacement
                + "\\",\\"confirm_password\\":\\"" + confirmation + "\\"}";
        return new GatewayRequest("POST", "/users/me/change-password", null,
                Map.of("authorization", List.of("Bearer " + token), "content-type", List.of("application/json")),
                json.getBytes(StandardCharsets.UTF_8), null);
    }

    private static GatewayRequest bearerRequest(String token) {
        return new GatewayRequest("GET", "/whoami", null, Map.of("authorization", List.of("Bearer " + token)),
                new byte[0], null);
    }

    private static final class EmptyApiTokenStore implements ApiTokenStore {
        @Override public ApiTokenRecord create(ApiTokenRecord record) { throw new UnsupportedOperationException(); }
        @Override public Optional<ApiTokenRecord> find(String jti) { return Optional.empty(); }
        @Override public List<ApiTokenRecord> list(String subject, boolean allSubjects) { return List.of(); }
        @Override public boolean revoke(String jti, String subject, boolean allSubjects, long revokedAt) { return false; }
    }

    private record Fixture(JdbcIdentityStore identities, UserRecord user, AuthService auth, AuthApi login, PasswordApi passwords) {
        private GatewayRequest loginRequest(String password) {
            return PasswordApiE2ETest.loginRequest(user.username(), password);
        }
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

# Fix the E2E login helper to use its fixture username rather than a placeholder.
p = BASE / 'core/src/test/java/icu/funkye/clever/auth/PasswordApiE2ETest.java'
text = p.read_text(encoding='utf-8')
text = text.replace('GatewayResponse login = f.login.login(loginRequest(OLD));', 'GatewayResponse login = f.login.login(f.loginRequest(OLD));')
text = text.replace('assertThat(f.login.login(loginRequest(OLD)).status()).isEqualTo(401);', 'assertThat(f.login.login(f.loginRequest(OLD)).status()).isEqualTo(401);')
text = text.replace('assertThat(f.login.login(loginRequest(NEXT)).status()).isEqualTo(200);', 'assertThat(f.login.login(f.loginRequest(NEXT)).status()).isEqualTo(200);')
text = text.replace('String token = JSON.readTree(f.login.login(loginRequest(OLD)).body()).path("access_token").asText();', 'String token = JSON.readTree(f.login.login(f.loginRequest(OLD)).body()).path("access_token").asText();')
text = text.replace('assertThat(f.login.login(loginRequest(OLD)).status()).isEqualTo(200);', 'assertThat(f.login.login(f.loginRequest(OLD)).status()).isEqualTo(200);')
text = text.replace('assertThat(f.login.login(loginRequest(NEXT)).status()).isEqualTo(401);', 'assertThat(f.login.login(f.loginRequest(NEXT)).status()).isEqualTo(401);')
start = text.find('    private static GatewayRequest loginRequest(String password) {')
end = text.find('    private static GatewayRequest loginRequest(String username, String password) {')
if start < 0 or end < 0 or end <= start:
    raise SystemExit('PasswordApiE2ETest helper anchors missing')
text = text[:start] + text[end:]
p.write_text(text, encoding='utf-8')

write('core/src/test/java/icu/funkye/clever/persistence/JdbcCredentialFenceCrossDatabaseTest.java', '''package icu.funkye.clever.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import icu.funkye.clever.auth.PasswordHasher;
import icu.funkye.clever.auth.SessionTokenRecord;
import icu.funkye.clever.persistence.jdbc.JdbcLocalCredentialStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class JdbcCredentialFenceCrossDatabaseTest {
    @Test void mysql() throws Exception {
        String url = env("CLEVER_TEST_MYSQL_URL");
        assumeTrue(url != null, "real MySQL not configured");
        exercise(new DriverManagerDataSource(url, env("CLEVER_TEST_MYSQL_USER"), env("CLEVER_TEST_MYSQL_PASSWORD")),
                StandardDatabaseDialect.MYSQL);
    }

    @Test void postgres() throws Exception {
        String url = env("CLEVER_TEST_POSTGRES_URL");
        assumeTrue(url != null, "real PostgreSQL not configured");
        exercise(new DriverManagerDataSource(url, env("CLEVER_TEST_POSTGRES_USER"), env("CLEVER_TEST_POSTGRES_PASSWORD")),
                StandardDatabaseDialect.POSTGRESQL);
    }

    private static void exercise(DataSource ds, DatabaseDialect dialect) throws Exception {
        new JdbcSchemaMigrator(ds, dialect, List.of(new AuthJdbcModule())).migrate();
        String userId = UUID.randomUUID().toString();
        String oldHash = hash("correct-password-123");
        String nextHash = hash("replacement-password-456");
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) "
                    + "VALUES ('" + userId + "','fence-" + userId.substring(0, 8) + "',NULL,NULL,'" + oldHash + "',TRUE,FALSE,1,1,0)");
        }
        JdbcSessionTokenStore sessions = new JdbcSessionTokenStore(ds);
        JdbcLocalCredentialStore credentials = new JdbcLocalCredentialStore(ds);

        // Publication wins the user-row lock first: a following credential rotation must revoke that session.
        assertThat(sessions.createForUserVersion(new SessionTokenRecord("before-" + userId, userId, 10, 5000, 0), 0)).isTrue();
        assertThat(credentials.changePasswordAndRevokeSessions(userId, 0, oldHash, nextHash, 2_000, 2)).isTrue();
        assertThat(sessions.find("before-" + userId)).get().extracting(SessionTokenRecord::revokedAt).isEqualTo(2L);

        // Password verification observed version 1, but rotation to version 2 commits before JTI publication:
        // the stale login must be fenced and cannot create a surviving post-reset session.
        String thirdHash = hash("third-password-789");
        assertThat(credentials.changePasswordAndRevokeSessions(userId, 1, nextHash, thirdHash, 3_000, 3)).isTrue();
        assertThat(sessions.createForUserVersion(new SessionTokenRecord("stale-" + userId, userId, 20, 5000, 0), 1)).isFalse();
        assertThat(sessions.find("stale-" + userId)).isEmpty();
        try (Connection c = ds.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT password_hash,version FROM clever_user WHERE id='" + userId + "'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo(thirdHash);
            assertThat(rs.getLong(2)).isEqualTo(2L);
        }
    }

    private static String hash(String raw) {
        char[] chars = raw.toCharArray();
        try { return PasswordHasher.hash(chars); }
        finally { java.util.Arrays.fill(chars, '\\0'); }
    }

    private static String env(String name) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? null : value;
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

# Update the real session cross-DB test to use the version-fenced insert API.
p = BASE / 'core/src/test/java/icu/funkye/clever/persistence/JdbcSessionTokenCrossDatabaseTest.java'
text = p.read_text(encoding='utf-8')
text = text.replace('.create(new SessionTokenRecord(', '.createForUserVersion(new SessionTokenRecord(')
# Known two direct calls each terminate with `, 0));`; attach expected version zero.
text = text.replace(', 0));\n', ', 0), 0);\n')
p.write_text(text, encoding='utf-8')

# Verify no production/session fixture still implements or calls the unsafe pre-fence create signature.
for p in (BASE / 'core/src').rglob('*.java'):
    text = p.read_text(encoding='utf-8')
    if 'SessionTokenStore' in text and 'void create(SessionTokenRecord' in text:
        raise SystemExit(f'unsafe SessionTokenStore.create fixture remains: {p}')

print('materialized atomic local password change and credential-version session fence')
