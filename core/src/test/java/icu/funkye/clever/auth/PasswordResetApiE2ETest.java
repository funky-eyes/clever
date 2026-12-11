package icu.funkye.clever.auth;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.AuditQuery;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.DataPlaneAuditService;
import icu.funkye.clever.audit.DataPlaneAuditSettings;
import icu.funkye.clever.audit.SecurityAuditService;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcPasswordResetStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.server.NettyHttp1TestServer;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class PasswordResetApiE2ETest {
    @Test
    void knownAndUnknownEmailsReturnIdenticalGenericResponseAndOnlyKnownUserGetsToken() throws Exception {
        try (Fixture f = fixture("enumeration", 5, true)) {
            var known = f.api.forgot(request("/auth/email/forgot-password", "{\"email\":\"USER@example.com\"}"));
            String token = f.token.get();
            var unknown = f.api.forgot(request("/auth/email/forgot-password", "{\"email\":\"missing@example.com\"}"));
            assertThat(known.status()).isEqualTo(200);
            assertThat(unknown.status()).isEqualTo(200);
            assertThat(known.body()).isEqualTo(unknown.body());
            assertThat(token).isNotBlank();
            try (Connection c = f.ds.getConnection();
                    Statement s = c.createStatement();
                    ResultSet rs = s.executeQuery("SELECT token_hash FROM clever_password_reset_token")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo(PasswordResetService.fingerprint(token));
                assertThat(rs.getString(1)).doesNotContain(token);
            }
            assertThat(f.parkedNanos.get())
                    .isGreaterThanOrEqualTo(Duration.ofMillis(250).toNanos());
        }
    }

    @Test
    void validTokenEnforcesSharedPasswordPolicyThenResetsAndCannotReplay() throws Exception {
        try (Fixture f = fixture("complete", 5, true)) {
            f.api.forgot(request("/auth/email/forgot-password", "{\"email\":\"user@example.com\"}"));
            String token = f.token.get();
            var valid = f.api.inspect(request("/auth/email/reset-password/" + token, null, token));
            assertThat(valid.status()).isEqualTo(200);
            var weak = f.api.complete(
                    request("/auth/email/reset-password/" + token, "{\"new_password\":\"short\"}", token));
            assertThat(weak.status()).isEqualTo(400);
            var ok = f.api.complete(request(
                    "/auth/email/reset-password/" + token,
                    "{\"new_password\":\"replacement-password-123\",\"confirm_password\":\"replacement-password-123\"}",
                    token));
            assertThat(ok.status()).isEqualTo(200);
            assertThat(f.api.inspect(request("/auth/email/reset-password/" + token, null, token))
                            .status())
                    .isEqualTo(400);
            UserRecord user = f.identities.findUserById("u1").orElseThrow();
            assertThat(PasswordHasher.verify("replacement-password-123".toCharArray(), user.passwordHash()))
                    .isTrue();
        }
    }

    @Test
    void rateLimitIsGenericForKnownAndUnknownIdentifiers() throws Exception {
        try (Fixture f = fixture("limit", 1, true)) {
            var store = new JdbcAuditTrailStore(f.ds);
            try (var queue = new DataPlaneAuditService(
                    new AuditTrailService(store, f.identities), new DataPlaneAuditSettings(false))) {
                var router = new Router();
                f.api.register(router, new SecurityAuditService(queue, true, false));
                try (var http = new NettyHttp1TestServer(router)) {
                    for (String email : java.util.List.of("user@example.com", "missing@example.com")) {
                        String body = "{\"email\":\"" + email + "\"}";
                        String path = "/auth/email/forgot-password";
                        assertThat(http.post(path, null, body).statusCode()).isEqualTo(200);
                        var blocked = http.post(path, null, body);
                        assertThat(blocked.statusCode()).isEqualTo(429);
                        assertThat(blocked.headers().firstValue("cache-control"))
                                .contains("no-store");
                        assertThat(blocked.headers().firstValue("retry-after")).isPresent();
                    }
                }
            }
            var events = store.search(new AuditQuery(null, null, "security_event", null, null, null, null, 10, 0));
            assertThat(events).hasSize(2).allSatisfy(event -> {
                assertThat(event.resourceName()).isEqualTo("password_reset");
                assertThat(event.userId()).isNull();
                assertThat(event.contextJson()).contains("rate_limit", "quota_exceeded", "429");
            });
            assertThat(events.toString()).doesNotContain("user@example.com", "missing@example.com", f.token.get());
        }
    }

    @Test
    void registeringWithoutAuditPreservesRecoveryLimitAndDoesNotRecordEvents() throws Exception {
        try (Fixture f = fixture("no-audit", 1, true)) {
            var router = new Router();
            f.api.register(router);
            try (var http = new NettyHttp1TestServer(router)) {
                String path = "/auth/email/forgot-password";
                String body = "{\"email\":\"user@example.com\"}";
                assertThat(http.post(path, null, body).statusCode()).isEqualTo(200);
                var blocked = http.post(path, null, body);
                assertThat(blocked.statusCode()).isEqualTo(429);
                assertThat(blocked.headers().firstValue("cache-control")).contains("no-store");
            }
            assertThat(new JdbcAuditTrailStore(f.ds)
                            .search(new AuditQuery(null, null, "security_event", null, null, null, null, 10, 0)))
                    .isEmpty();
        }
    }

    @Test
    void disabledRecoveryRejectsAllPublicRecoveryEndpoints() throws Exception {
        try (Fixture f = fixture("disabled", 5, false)) {
            assertThat(f.api.forgot(request("/auth/email/forgot-password", "{\"email\":\"user@example.com\"}"))
                            .status())
                    .isEqualTo(403);
            assertThat(f.api.inspect(request("/auth/email/reset-password/x", null, "x"))
                            .status())
                    .isEqualTo(403);
            assertThat(f.api.complete(request(
                                    "/auth/email/reset-password/x",
                                    "{\"new_password\":\"replacement-password-123\"}",
                                    "x"))
                            .status())
                    .isEqualTo(403);
        }
    }

    private static Fixture fixture(String name, int limit, boolean enabled) throws Exception {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:h2:mem:reset-api-" + name + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        hc.setUsername("sa");
        hc.setPassword("");
        HikariDataSource ds = new HikariDataSource(hc);
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate(
                    "INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) VALUES('u1','user','user@example.com','User','"
                            + hash("initial-password-123") + "',TRUE,FALSE,1,1,0)");
        }
        JdbcIdentityStore identities = new JdbcIdentityStore(ds);
        JdbcPasswordResetStore store = new JdbcPasswordResetStore(ds);
        AtomicReference<String> token = new AtomicReference<>();
        PasswordResetNotifier notifier = (email, display, raw, expires) -> token.set(raw);
        PasswordResetSettings settings = new PasswordResetSettings(
                enabled,
                Duration.ofMinutes(60),
                limit,
                Duration.ofMinutes(15),
                true,
                Duration.ofMillis(250),
                new PasswordResetSettings.Smtp(
                        false, null, 587, null, null, null, "Clever", true, false, Duration.ofSeconds(5), null));
        AtomicLong now = new AtomicLong(10_000);
        AtomicLong nano = new AtomicLong(0);
        AtomicLong parked = new AtomicLong();
        PasswordResetService service = new PasswordResetService(
                identities,
                store,
                PasswordPolicy.defaults(),
                settings,
                notifier,
                new SecureRandom(),
                now::get,
                nano::get,
                nanos -> {
                    parked.addAndGet(nanos);
                    nano.addAndGet(nanos);
                });
        return new Fixture(ds, identities, new PasswordResetApi(service), token, parked);
    }

    private static String hash(String raw) {
        char[] chars = raw.toCharArray();
        try {
            return PasswordHasher.hash(chars);
        } finally {
            java.util.Arrays.fill(chars, '\0');
        }
    }

    private static GatewayRequest request(String path, String body) {
        return request(path, body, path.substring(path.lastIndexOf('/') + 1));
    }

    private static GatewayRequest request(String path, String body, String token) {
        Map<String, String> params = path.contains("reset-password/") ? Map.of("token", token) : Map.of();
        return new GatewayRequest(
                "POST",
                path,
                "",
                Map.of(),
                body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8),
                null,
                params);
    }

    private record Fixture(
            HikariDataSource ds,
            JdbcIdentityStore identities,
            PasswordResetApi api,
            AtomicReference<String> token,
            AtomicLong parkedNanos)
            implements AutoCloseable {
        @Override
        public void close() {
            ds.close();
        }
    }
}
