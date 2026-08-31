from pathlib import Path

BASE = "9f996dcd82b8fba7eb027be2f4a48bb4e451e849"


def write(path, content):
    p = Path(path)
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(content, encoding="utf-8")


def replace_once(path, old, new):
    p = Path(path)
    text = p.read_text(encoding="utf-8")
    if text.count(old) != 1:
        raise SystemExit(f"expected exactly one anchor in {path}: {old[:80]!r}, found {text.count(old)}")
    p.write_text(text.replace(old, new, 1), encoding="utf-8")


write("core/src/main/java/icu/funkye/clever/auth/LoginProtectionStore.java", r'''package icu.funkye.clever.auth;

/** Durable, multi-replica login failure and lockout state. Unknown logins must never be persisted here. */
public interface LoginProtectionStore {
    boolean isLocked(String userId, long nowEpochMillis) throws Exception;

    LoginFailure recordFailure(String userId, long nowEpochMillis, int maxFailedAttempts,
                               long lockoutMillis) throws Exception;

    /**
     * Atomically accepts a successful password verification only when the account is not currently locked,
     * then clears prior failures. This fences a correct login racing with a threshold-crossing failure.
     */
    boolean acceptSuccess(String userId, long nowEpochMillis) throws Exception;

    record LoginFailure(int failedCount, long lockedUntilEpochMillis) {
        public LoginFailure {
            if (failedCount < 0 || lockedUntilEpochMillis < 0) {
                throw new IllegalArgumentException("login failure state must be non-negative");
            }
        }

        public boolean locked(long nowEpochMillis) {
            return lockedUntilEpochMillis > nowEpochMillis;
        }
    }
}
''')

write("core/src/main/java/icu/funkye/clever/auth/LoginProtectionSettings.java", r'''package icu.funkye.clever.auth;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;

/** Bounded interactive-login brute-force and timing protections. */
public record LoginProtectionSettings(
        int maxFailedAttempts,
        Duration lockout,
        Duration minimumFailureDuration) {

    public LoginProtectionSettings {
        Objects.requireNonNull(lockout, "lockout");
        Objects.requireNonNull(minimumFailureDuration, "minimumFailureDuration");
        if (maxFailedAttempts < 1 || maxFailedAttempts > 100) {
            throw new IllegalArgumentException("Login max failed attempts must be between 1 and 100");
        }
        if (lockout.compareTo(Duration.ofSeconds(1)) < 0 || lockout.compareTo(Duration.ofDays(1)) > 0) {
            throw new IllegalArgumentException("Login lockout must be between 1 second and 1 day");
        }
        if (minimumFailureDuration.isNegative() || minimumFailureDuration.compareTo(Duration.ofSeconds(5)) > 0) {
            throw new IllegalArgumentException("Login minimum failure duration must be between 0 and 5 seconds");
        }
    }

    public static LoginProtectionSettings fromSystem() {
        return from(System.getenv());
    }

    static LoginProtectionSettings from(Map<String, String> env) {
        Objects.requireNonNull(env, "env");
        int attempts = integer(env, "CLEVER_LOGIN_MAX_FAILED_ATTEMPTS", 10);
        long lockoutSeconds = longValue(env, "CLEVER_LOGIN_LOCKOUT_SECONDS", 60);
        long minimumMillis = longValue(env, "CLEVER_LOGIN_FAILURE_MIN_RESPONSE_MS", 250);
        return new LoginProtectionSettings(attempts, Duration.ofSeconds(lockoutSeconds),
                Duration.ofMillis(minimumMillis));
    }

    private static int integer(Map<String, String> env, String name, int fallback) {
        String raw = nonBlank(env.get(name));
        if (raw == null) return fallback;
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be an integer", e);
        }
    }

    private static long longValue(Map<String, String> env, String name, long fallback) {
        String raw = nonBlank(env.get(name));
        if (raw == null) return fallback;
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be an integer", e);
        }
    }

    private static String nonBlank(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
''')

write("core/src/main/java/icu/funkye/clever/persistence/AuthJdbcModule.java", r'''package icu.funkye.clever.persistence;

import icu.funkye.clever.auth.LoginProtectionStore;
import icu.funkye.clever.persistence.jdbc.JdbcLoginProtectionStore;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

/** Independent JDBC module for durable interactive-login brute-force protection. */
public final class AuthJdbcModule implements JdbcStoreModule, JdbcMigrationModule {
    @Override public String id() { return "auth"; }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        stores.add(LoginProtectionStore.class, new JdbcLoginProtectionStore(context.dataSource()));
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(new JdbcMigration(1, "Durable interactive login failure lockout", AuthJdbcModule::createTables));
    }

    private static void createTables(Connection connection) throws java.sql.SQLException {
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
}
''')

write("core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLoginProtectionStore.java", r'''package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.LoginProtectionStore;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import javax.sql.DataSource;

/** JDBC login lockout store. The clever_user row is the durable mutex shared by all replicas. */
public final class JdbcLoginProtectionStore implements LoginProtectionStore {
    private final DataSource dataSource;

    public JdbcLoginProtectionStore(DataSource dataSource) {
        if (dataSource == null) throw new IllegalArgumentException("dataSource is required");
        this.dataSource = dataSource;
    }

    @Override
    public boolean isLocked(String userId, long nowEpochMillis) throws Exception {
        requireUserId(userId);
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT locked_until FROM clever_login_failure WHERE user_id=?")) {
            statement.setString(1, userId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() && rs.getLong(1) > nowEpochMillis;
            }
        }
    }

    @Override
    public LoginFailure recordFailure(String userId, long nowEpochMillis, int maxFailedAttempts,
                                      long lockoutMillis) throws Exception {
        requireUserId(userId);
        if (maxFailedAttempts < 1) throw new IllegalArgumentException("maxFailedAttempts must be positive");
        if (lockoutMillis <= 0) throw new IllegalArgumentException("lockoutMillis must be positive");
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                if (!lockUser(connection, userId)) {
                    connection.rollback();
                    return new LoginFailure(maxFailedAttempts, Math.addExact(nowEpochMillis, lockoutMillis));
                }
                FailureState current = state(connection, userId);
                if (current != null && current.lockedUntil > nowEpochMillis) {
                    connection.commit();
                    return new LoginFailure(current.failedCount, current.lockedUntil);
                }
                int nextCount;
                if (current == null || current.lockedUntil > 0) {
                    nextCount = 1;
                } else {
                    nextCount = Math.min(maxFailedAttempts, Math.addExact(current.failedCount, 1));
                }
                long lockedUntil = nextCount >= maxFailedAttempts
                        ? Math.addExact(nowEpochMillis, lockoutMillis) : 0L;
                if (current == null) insert(connection, userId, nextCount, lockedUntil, nowEpochMillis);
                else update(connection, userId, nextCount, lockedUntil, nowEpochMillis);
                connection.commit();
                return new LoginFailure(nextCount, lockedUntil);
            } catch (Exception e) {
                rollbackQuietly(connection);
                throw e;
            }
        }
    }

    @Override
    public boolean acceptSuccess(String userId, long nowEpochMillis) throws Exception {
        requireUserId(userId);
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                if (!lockUser(connection, userId)) {
                    connection.rollback();
                    return false;
                }
                FailureState current = state(connection, userId);
                if (current != null && current.lockedUntil > nowEpochMillis) {
                    connection.commit();
                    return false;
                }
                try (PreparedStatement delete = connection.prepareStatement(
                        "DELETE FROM clever_login_failure WHERE user_id=?")) {
                    delete.setString(1, userId);
                    delete.executeUpdate();
                }
                connection.commit();
                return true;
            } catch (Exception e) {
                rollbackQuietly(connection);
                throw e;
            }
        }
    }

    private static boolean lockUser(Connection connection, String userId) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT id FROM clever_user WHERE id=? FOR UPDATE")) {
            statement.setString(1, userId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static FailureState state(Connection connection, String userId) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT failed_count,locked_until FROM clever_login_failure WHERE user_id=?")) {
            statement.setString(1, userId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? new FailureState(rs.getInt(1), rs.getLong(2)) : null;
            }
        }
    }

    private static void insert(Connection connection, String userId, int failedCount,
                               long lockedUntil, long updatedAt) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO clever_login_failure(user_id,failed_count,locked_until,updated_at) VALUES (?,?,?,?)")) {
            statement.setString(1, userId);
            statement.setInt(2, failedCount);
            statement.setLong(3, lockedUntil);
            statement.setLong(4, updatedAt);
            statement.executeUpdate();
        }
    }

    private static void update(Connection connection, String userId, int failedCount,
                               long lockedUntil, long updatedAt) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE clever_login_failure SET failed_count=?,locked_until=?,updated_at=? WHERE user_id=?")) {
            statement.setInt(1, failedCount);
            statement.setLong(2, lockedUntil);
            statement.setLong(3, updatedAt);
            statement.setString(4, userId);
            if (statement.executeUpdate() != 1) throw new IllegalStateException("login failure row disappeared while user lock held");
        }
    }

    private static void rollbackQuietly(Connection connection) {
        try { connection.rollback(); } catch (Exception ignored) { }
    }

    private static void requireUserId(String userId) {
        if (userId == null || userId.isBlank()) throw new IllegalArgumentException("userId is required");
    }

    private record FailureState(int failedCount, long lockedUntil) { }
}
''')

# Unknown/disabled/no-password accounts must still spend one PBKDF2 verification unit.
replace_once(
    "core/src/main/java/icu/funkye/clever/auth/PasswordHasher.java",
    '    private static final Base64.Decoder B64D = Base64.getUrlDecoder();\n',
    '    private static final Base64.Decoder B64D = Base64.getUrlDecoder();\n'
    '    private static final byte[] DUMMY_SALT = new byte[] {\n'
    '            0x43, 0x6c, 0x65, 0x76, 0x65, 0x72, 0x2d, 0x4c,\n'
    '            0x6f, 0x67, 0x69, 0x6e, 0x2d, 0x44, 0x75, 0x6d\n'
    '    };\n'
    '    private static final byte[] DUMMY_EXPECTED = new byte[KEY_BITS / 8];\n'
)
replace_once(
    "core/src/main/java/icu/funkye/clever/auth/PasswordHasher.java",
    '    private static byte[] derive(char[] password, byte[] salt, int iterations) {\n',
    '''    /** Spend the same PBKDF2 work for a login that has no usable stored password hash. */
    static void consumeVerificationWork(char[] password) {
        if (password == null) return;
        byte[] actual = derive(password, DUMMY_SALT, ITERATIONS);
        MessageDigest.isEqual(actual, DUMMY_EXPECTED);
    }

    private static byte[] derive(char[] password, byte[] salt, int iterations) {
'''
)

write("core/src/main/java/icu/funkye/clever/auth/AuthApi.java", r'''package icu.funkye.clever.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

/** Local interactive login. Successful login issues token_use=session, never an API catalog token. */
public final class AuthApi {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, String> SENSITIVE_JSON_HEADERS = Map.of(
            "content-type", "application/json; charset=utf-8",
            "cache-control", "no-store",
            "pragma", "no-cache");

    private final IdentityStore identities;
    private final LocalJwtService jwt;
    private final long sessionTtlSeconds;
    private final LoginProtectionStore loginProtection;
    private final LoginProtectionSettings loginSettings;
    private final LongSupplier epochMillis;
    private final LongSupplier nanoTime;
    private final LongConsumer parkNanos;

    public AuthApi(IdentityStore identities, LocalJwtService jwt, CleverConfig config,
                   LoginProtectionStore loginProtection, LoginProtectionSettings loginSettings) {
        this(identities, jwt, config.sessionTtl().toSeconds(), loginProtection, loginSettings,
                System::currentTimeMillis, System::nanoTime, LockSupport::parkNanos);
    }

    AuthApi(IdentityStore identities, LocalJwtService jwt, long sessionTtlSeconds,
            LoginProtectionStore loginProtection, LoginProtectionSettings loginSettings,
            LongSupplier epochMillis, LongSupplier nanoTime, LongConsumer parkNanos) {
        this.identities = java.util.Objects.requireNonNull(identities, "identities");
        this.jwt = java.util.Objects.requireNonNull(jwt, "jwt");
        if (sessionTtlSeconds <= 0) throw new IllegalArgumentException("sessionTtlSeconds must be positive");
        this.sessionTtlSeconds = sessionTtlSeconds;
        this.loginProtection = java.util.Objects.requireNonNull(loginProtection, "loginProtection");
        this.loginSettings = java.util.Objects.requireNonNull(loginSettings, "loginSettings");
        this.epochMillis = java.util.Objects.requireNonNull(epochMillis, "epochMillis");
        this.nanoTime = java.util.Objects.requireNonNull(nanoTime, "nanoTime");
        this.parkNanos = java.util.Objects.requireNonNull(parkNanos, "parkNanos");
    }

    public void register(Router router) {
        router.post("/auth/login", this::login);
    }

    GatewayResponse login(GatewayRequest request) {
        if (!jwt.configured()) return error(503, "CLEVER_JWT_SECRET is required before interactive sessions can be issued");
        long startedNanos = nanoTime.getAsLong();
        char[] password = null;
        try {
            Credentials credentials = credentials(request);
            password = credentials.password().toCharArray();
            UserRecord user = identities.findUserByLogin(credentials.login()).orElse(null);
            long nowMillis = epochMillis.getAsLong();
            if (user == null || !user.enabled() || user.passwordHash() == null) {
                PasswordHasher.consumeVerificationWork(password);
                return invalidCredentials(startedNanos);
            }
            if (loginProtection.isLocked(user.id(), nowMillis)) {
                PasswordHasher.consumeVerificationWork(password);
                return invalidCredentials(startedNanos);
            }
            if (!PasswordHasher.verify(password, user.passwordHash())) {
                loginProtection.recordFailure(user.id(), nowMillis, loginSettings.maxFailedAttempts(),
                        loginSettings.lockout().toMillis());
                return invalidCredentials(startedNanos);
            }
            // Password verification is intentionally outside the DB critical section. The success publication then
            // locks the user row and fails closed if another replica crossed the lockout threshold in the meantime.
            if (!loginProtection.acceptSuccess(user.id(), nowMillis)) {
                return invalidCredentials(startedNanos);
            }
            long nowSeconds = Math.floorDiv(nowMillis, 1_000L);
            long expires = Math.addExact(nowSeconds, sessionTtlSeconds);
            String accessToken = jwt.issueSessionToken(user.id(), null, nowSeconds, expires);
            ObjectNode body = JSON.createObjectNode();
            body.put("access_token", accessToken);
            body.put("token_type", "bearer");
            body.put("token_use", "session");
            body.put("expires_in", sessionTtlSeconds);
            return new GatewayResponse(200, SENSITIVE_JSON_HEADERS,
                    body.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            return error(400, e.getMessage());
        } catch (Exception e) {
            return error(500, "Authentication service unavailable");
        } finally {
            if (password != null) Arrays.fill(password, '\0');
        }
    }

    private GatewayResponse invalidCredentials(long startedNanos) {
        enforceMinimumFailureDuration(startedNanos);
        return unauthorized("Invalid credentials");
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

    private static Credentials credentials(GatewayRequest request) throws Exception {
        String authorization = request.header("authorization");
        if (authorization != null && authorization.regionMatches(true, 0, "Basic ", 0, 6)) {
            byte[] decoded;
            try { decoded = Base64.getDecoder().decode(authorization.substring(6).trim()); }
            catch (IllegalArgumentException e) { throw new IllegalArgumentException("Malformed Basic credentials"); }
            String pair = new String(decoded, StandardCharsets.UTF_8);
            int colon = pair.indexOf(':');
            if (colon <= 0) throw new IllegalArgumentException("Malformed Basic credentials");
            return new Credentials(pair.substring(0, colon), pair.substring(colon + 1));
        }
        JsonNode body = JSON.readTree(request.body());
        if (body == null || !body.isObject()) throw new IllegalArgumentException("JSON credentials or Basic authentication required");
        JsonNode login = body.has("username") ? body.get("username") : body.get("login");
        JsonNode password = body.get("password");
        if (login == null || !login.isTextual() || login.asText().isBlank()
                || password == null || !password.isTextual() || password.asText().isEmpty()) {
            throw new IllegalArgumentException("username/login and password are required");
        }
        return new Credentials(login.asText(), password.asText());
    }

    private static GatewayResponse unauthorized(String message) {
        return new GatewayResponse(401, Map.of(
                "content-type", "application/json; charset=utf-8",
                "cache-control", "no-store",
                "pragma", "no-cache",
                "www-authenticate", "Basic realm=\"clever\", Bearer realm=\"clever\""), errorBytes(message));
    }

    private static GatewayResponse error(int status, String message) {
        return new GatewayResponse(status, SENSITIVE_JSON_HEADERS, errorBytes(message));
    }

    private static byte[] errorBytes(String message) {
        return JSON.createObjectNode().put("detail", message).toString().getBytes(StandardCharsets.UTF_8);
    }

    private record Credentials(String login, String password) {}
}
''')

replace_once(
    "core/src/main/java/icu/funkye/clever/CleverApplication.java",
    'import icu.funkye.clever.auth.LocalJwtService;\n',
    'import icu.funkye.clever.auth.LocalJwtService;\n'
    'import icu.funkye.clever.auth.LoginProtectionSettings;\n'
    'import icu.funkye.clever.auth.LoginProtectionStore;\n'
)
replace_once(
    "core/src/main/java/icu/funkye/clever/CleverApplication.java",
    '        IdentityStore identities = stores.require(IdentityStore.class);\n',
    '        IdentityStore identities = stores.require(IdentityStore.class);\n'
    '        LoginProtectionStore loginProtection = stores.require(LoginProtectionStore.class);\n'
    '        LoginProtectionSettings loginProtectionSettings = LoginProtectionSettings.fromSystem();\n'
)
replace_once(
    "core/src/main/java/icu/funkye/clever/CleverApplication.java",
    '        new AuthApi(identities, jwt, config).register(router);\n',
    '        new AuthApi(identities, jwt, config, loginProtection, loginProtectionSettings).register(router);\n'
)

for service in [
    "core/src/main/resources/META-INF/services/icu.funkye.clever.persistence.JdbcStoreModule",
    "core/src/main/resources/META-INF/services/icu.funkye.clever.persistence.JdbcMigrationModule",
]:
    p = Path(service)
    lines = [line for line in p.read_text(encoding="utf-8").splitlines() if line.strip()]
    provider = "icu.funkye.clever.persistence.AuthJdbcModule"
    if provider in lines:
        raise SystemExit(f"AuthJdbcModule already registered in {service}")
    lines.append(provider)
    p.write_text("\n".join(lines) + "\n", encoding="utf-8")

write("core/src/test/java/icu/funkye/clever/auth/LoginProtectionSettingsTest.java", r'''package icu.funkye.clever.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LoginProtectionSettingsTest {
    @Test
    void defaultsAreBoundedAndSecure() {
        LoginProtectionSettings settings = LoginProtectionSettings.from(Map.of());
        assertThat(settings.maxFailedAttempts()).isEqualTo(10);
        assertThat(settings.lockout()).isEqualTo(Duration.ofSeconds(60));
        assertThat(settings.minimumFailureDuration()).isEqualTo(Duration.ofMillis(250));
    }

    @Test
    void rejectsUnsafeOrMalformedValues() {
        assertThatThrownBy(() -> LoginProtectionSettings.from(Map.of("CLEVER_LOGIN_MAX_FAILED_ATTEMPTS", "0")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LoginProtectionSettings.from(Map.of("CLEVER_LOGIN_LOCKOUT_SECONDS", "0")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LoginProtectionSettings.from(Map.of("CLEVER_LOGIN_FAILURE_MIN_RESPONSE_MS", "5001")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LoginProtectionSettings.from(Map.of("CLEVER_LOGIN_MAX_FAILED_ATTEMPTS", "nope")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
''')

write("core/src/test/java/icu/funkye/clever/auth/AuthApiLoginProtectionTest.java", r'''package icu.funkye.clever.auth;

import static org.assertj.core.api.Assertions.assertThat;

import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;
import org.junit.jupiter.api.Test;

class AuthApiLoginProtectionTest {
    private static final String PASSWORD = "correct-password-123";
    private static final String JWT_SECRET = "login-test-secret-login-test-secret-1234";

    @Test
    void locksKnownAccountWithoutDisclosingLockAndRecoversAfterExpiry() {
        UserRecord user = user("alice", PASSWORD);
        InMemoryLoginProtectionStore protection = new InMemoryLoginProtectionStore();
        AtomicLong now = new AtomicLong(1_800_000_000_000L);
        AuthApi api = api(identity(user), protection, now, new LoginProtectionSettings(
                1, Duration.ofSeconds(60), Duration.ZERO), new AtomicLong(), ignored -> { });

        GatewayResponse bad = api.login(request("alice", "wrong-password-123"));
        assertThat(bad.status()).isEqualTo(401);
        assertSensitiveNoStore(bad);
        assertThat(protection.lockedUntil).isEqualTo(now.get() + 60_000L);

        GatewayResponse lockedCorrect = api.login(request("alice", PASSWORD));
        assertThat(lockedCorrect.status()).isEqualTo(401);
        assertThat(lockedCorrect.body()).isEqualTo(bad.body());
        assertThat(protection.lockedUntil).isEqualTo(now.get() + 60_000L);

        now.addAndGet(60_001L);
        GatewayResponse recovered = api.login(request("alice", PASSWORD));
        assertThat(recovered.status()).isEqualTo(200);
        assertSensitiveNoStore(recovered);
        assertThat(new String(recovered.body(), StandardCharsets.UTF_8)).contains("\"token_use\":\"session\"");
        assertThat(protection.failures).isZero();
        assertThat(protection.lockedUntil).isZero();
    }

    @Test
    void unknownUserHasSameExternalFailureShapeAndDoesNotCreatePersistentState() {
        InMemoryLoginProtectionStore protection = new InMemoryLoginProtectionStore();
        AtomicLong now = new AtomicLong(1_800_000_000_000L);
        AuthApi api = api(identity(null), protection, now, new LoginProtectionSettings(
                10, Duration.ofSeconds(60), Duration.ZERO), new AtomicLong(), ignored -> { });

        GatewayResponse response = api.login(request("missing-user", "wrong-password-123"));
        assertThat(response.status()).isEqualTo(401);
        assertSensitiveNoStore(response);
        assertThat(new String(response.body(), StandardCharsets.UTF_8)).isEqualTo("{\"detail\":\"Invalid credentials\"}");
        assertThat(protection.recordFailureCalls).isZero();
    }

    @Test
    void enforcesConfiguredFailureFloorWithoutSleepingTheNettyEventLoop() {
        AtomicLong now = new AtomicLong(1_800_000_000_000L);
        AtomicLong nanos = new AtomicLong();
        AtomicLong parked = new AtomicLong();
        LongConsumer park = remaining -> {
            parked.addAndGet(remaining);
            nanos.addAndGet(remaining);
        };
        AuthApi api = api(identity(null), new InMemoryLoginProtectionStore(), now,
                new LoginProtectionSettings(10, Duration.ofSeconds(60), Duration.ofMillis(250)), nanos, park);

        GatewayResponse response = api.login(request("missing-user", "wrong-password-123"));
        assertThat(response.status()).isEqualTo(401);
        assertThat(parked.get()).isEqualTo(Duration.ofMillis(250).toNanos());
    }

    private static AuthApi api(IdentityStore identities, LoginProtectionStore protection, AtomicLong now,
                               LoginProtectionSettings settings, AtomicLong nanos, LongConsumer park) {
        return new AuthApi(identities, new LocalJwtService(Optional.of(JWT_SECRET)), 3600,
                protection, settings, now::get, nanos::get, park);
    }

    private static IdentityStore identity(UserRecord user) {
        return (IdentityStore) Proxy.newProxyInstance(IdentityStore.class.getClassLoader(),
                new Class<?>[]{IdentityStore.class}, (proxy, method, args) -> {
                    if (method.getName().equals("findUserByLogin")) return Optional.ofNullable(user);
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private static UserRecord user(String username, String password) {
        char[] chars = password.toCharArray();
        try {
            return new UserRecord("user-1", username, null, null, PasswordHasher.hash(chars), true, false, 1, 1, 0);
        } finally {
            java.util.Arrays.fill(chars, '\0');
        }
    }

    private static GatewayRequest request(String login, String password) {
        String json = "{\"username\":\"" + login + "\",\"password\":\"" + password + "\"}";
        return new GatewayRequest("POST", "/auth/login", null,
                Map.of("content-type", List.of("application/json")),
                json.getBytes(StandardCharsets.UTF_8), null);
    }

    private static void assertSensitiveNoStore(GatewayResponse response) {
        assertThat(response.headers()).containsEntry("cache-control", "no-store")
                .containsEntry("pragma", "no-cache")
                .containsEntry("content-type", "application/json; charset=utf-8");
    }

    private static final class InMemoryLoginProtectionStore implements LoginProtectionStore {
        private int failures;
        private long lockedUntil;
        private int recordFailureCalls;

        @Override public synchronized boolean isLocked(String userId, long nowEpochMillis) {
            return lockedUntil > nowEpochMillis;
        }

        @Override public synchronized LoginFailure recordFailure(String userId, long nowEpochMillis,
                                                                 int maxFailedAttempts, long lockoutMillis) {
            recordFailureCalls++;
            if (lockedUntil > nowEpochMillis) return new LoginFailure(failures, lockedUntil);
            if (lockedUntil > 0) failures = 0;
            lockedUntil = 0;
            failures++;
            if (failures >= maxFailedAttempts) lockedUntil = nowEpochMillis + lockoutMillis;
            return new LoginFailure(failures, lockedUntil);
        }

        @Override public synchronized boolean acceptSuccess(String userId, long nowEpochMillis) {
            if (lockedUntil > nowEpochMillis) return false;
            failures = 0;
            lockedUntil = 0;
            return true;
        }
    }
}
''')

jdbc_test_helper = r'''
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
'''

write("core/src/test/java/icu/funkye/clever/persistence/JdbcLoginProtectionStoreTest.java", r'''package icu.funkye.clever.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import icu.funkye.clever.auth.LoginProtectionStore;
import icu.funkye.clever.persistence.jdbc.JdbcLoginProtectionStore;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class JdbcLoginProtectionStoreTest {
    @Test
    void lockoutDoesNotExtendAndExpiredLockStartsANewFailureSequence() throws Exception {
        Fixture fixture = fixture();
        LoginProtectionStore store = fixture.store;
        long now = 10_000L;
        assertThat(store.recordFailure(fixture.userId, now, 3, 1_000).failedCount()).isEqualTo(1);
        assertThat(store.recordFailure(fixture.userId, now + 1, 3, 1_000).failedCount()).isEqualTo(2);
        LoginProtectionStore.LoginFailure locked = store.recordFailure(fixture.userId, now + 2, 3, 1_000);
        assertThat(locked.failedCount()).isEqualTo(3);
        assertThat(locked.lockedUntilEpochMillis()).isEqualTo(now + 1_002);
        assertThat(store.isLocked(fixture.userId, now + 500)).isTrue();

        LoginProtectionStore.LoginFailure stillLocked = store.recordFailure(fixture.userId, now + 500, 3, 1_000);
        assertThat(stillLocked).isEqualTo(locked);
        assertThat(store.acceptSuccess(fixture.userId, now + 500)).isFalse();

        LoginProtectionStore.LoginFailure restarted = store.recordFailure(fixture.userId, now + 1_002, 3, 1_000);
        assertThat(restarted.failedCount()).isEqualTo(1);
        assertThat(restarted.lockedUntilEpochMillis()).isZero();
        assertThat(store.acceptSuccess(fixture.userId, now + 1_003)).isTrue();
        assertThat(store.isLocked(fixture.userId, now + 1_003)).isFalse();
        assertThat(failureRowCount(fixture.dataSource, fixture.userId)).isZero();
    }

    @Test
    void concurrentFailuresUseTheUserRowAsADurableCrossReplicaMutex() throws Exception {
        Fixture fixture = fixture();
        int attempts = 20;
        int threshold = 10;
        long now = 20_000L;
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            java.util.ArrayList<Future<?>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < attempts; i++) {
                futures.add(executor.submit(() -> {
                    start.await();
                    fixture.store.recordFailure(fixture.userId, now, threshold, 60_000);
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) future.get();
        }
        assertThat(fixture.store.isLocked(fixture.userId, now + 1)).isTrue();
        try (Connection connection = fixture.dataSource.getConnection();
             var statement = connection.prepareStatement(
                     "SELECT failed_count,locked_until FROM clever_login_failure WHERE user_id=?")) {
            statement.setString(1, fixture.userId);
            try (ResultSet rs = statement.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(threshold);
                assertThat(rs.getLong(2)).isEqualTo(now + 60_000);
            }
        }
    }

    private static Fixture fixture() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        DataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:login_" + suffix + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.H2, List.of(new AuthJdbcModule())).migrate();
        String userId = UUID.randomUUID().toString();
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) "
                    + "VALUES ('" + userId + "','login-user',NULL,NULL,NULL,TRUE,FALSE,1,1,0)");
        }
        return new Fixture(dataSource, new JdbcLoginProtectionStore(dataSource), userId);
    }

    private static int failureRowCount(DataSource dataSource, String userId) throws Exception {
        try (Connection connection = dataSource.getConnection();
             var statement = connection.prepareStatement("SELECT COUNT(*) FROM clever_login_failure WHERE user_id=?")) {
            statement.setString(1, userId);
            try (ResultSet rs = statement.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private record Fixture(DataSource dataSource, JdbcLoginProtectionStore store, String userId) { }
''' + jdbc_test_helper + r'''}
''')

write("core/src/test/java/icu/funkye/clever/persistence/JdbcLoginProtectionCrossDatabaseTest.java", r'''package icu.funkye.clever.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import icu.funkye.clever.persistence.jdbc.JdbcLoginProtectionStore;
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

class JdbcLoginProtectionCrossDatabaseTest {
    @Test
    void mysql() throws Exception {
        exercise("CLEVER_TEST_MYSQL_URL", "CLEVER_TEST_MYSQL_USER", "CLEVER_TEST_MYSQL_PASSWORD",
                StandardDatabaseDialect.MYSQL);
    }

    @Test
    void postgres() throws Exception {
        exercise("CLEVER_TEST_POSTGRES_URL", "CLEVER_TEST_POSTGRES_USER", "CLEVER_TEST_POSTGRES_PASSWORD",
                StandardDatabaseDialect.POSTGRESQL);
    }

    private static void exercise(String urlName, String userName, String passwordName,
                                 StandardDatabaseDialect dialect) throws Exception {
        String url = System.getenv(urlName);
        assumeTrue(url != null && !url.isBlank(), urlName + " not configured");
        DataSource dataSource = new DriverManagerDataSource(url, System.getenv(userName), System.getenv(passwordName));
        new JdbcSchemaMigrator(dataSource, dialect, List.of(new AuthJdbcModule())).migrate();
        String userId = UUID.randomUUID().toString();
        String username = "login-" + userId.substring(0, 8);
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) "
                    + "VALUES ('" + userId + "','" + username + "',NULL,NULL,NULL,TRUE,FALSE,1,1,0)");
        }
        JdbcLoginProtectionStore store = new JdbcLoginProtectionStore(dataSource);
        assertThat(store.recordFailure(userId, 1_000, 2, 60_000).failedCount()).isEqualTo(1);
        assertThat(store.recordFailure(userId, 1_001, 2, 60_000).locked(1_002)).isTrue();
        assertThat(store.acceptSuccess(userId, 1_002)).isFalse();
        assertThat(store.acceptSuccess(userId, 61_002)).isTrue();
        assertThat(store.isLocked(userId, 61_002)).isFalse();
    }
''' + jdbc_test_helper + r'''}
''')

print("implemented durable multi-replica login hardening")
