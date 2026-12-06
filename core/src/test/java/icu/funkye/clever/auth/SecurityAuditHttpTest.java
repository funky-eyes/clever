package icu.funkye.clever.auth;

import icu.funkye.clever.audit.AuditQuery;
import icu.funkye.clever.audit.AuditRecord;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.DataPlaneAuditService;
import icu.funkye.clever.audit.DataPlaneAuditSettings;
import icu.funkye.clever.audit.SecurityAuditService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLoginProtectionStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.server.NettyHttp1TestServer;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class SecurityAuditHttpTest {
    private static final JsonMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void failedLoginEmitsAnEventWithoutTheSubmittedCredentials() throws Exception {
        var dataSource = dataSource();
        try (var database = dataSource.getConnection()) {
            new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.H2).migrate();
            var store = new JdbcAuditTrailStore(dataSource);
            var identities = new JdbcIdentityStore(dataSource);
            try (var queue = new DataPlaneAuditService(
                    new AuditTrailService(store, identities), new DataPlaneAuditSettings(false))) {
                var service = new SecurityAuditService(queue, true, false);
                try (var http = gateway(dataSource, identities, jwt(), service)) {
                    var response = http.post(
                            "/auth/login",
                            null,
                            "{\"username\":\"unknown-sensitive-login\",\"password\":\"sensitive-password\"}");
                    assertThat(response.statusCode()).isEqualTo(401);
                    assertThat(response.body()).isEqualTo("{\"detail\":\"Invalid credentials\"}");
                    assertThat(response.headers().firstValue("cache-control")).contains("no-store");
                }
            }

            assertThat(store.search(AuditQuery.latest(10))).singleElement().satisfies(event -> {
                assertThat(event.resourceType()).isEqualTo("security_event");
                assertThat(event.success()).isFalse();
                assertThat(event.toString()).doesNotContain("unknown-sensitive-login", "sensitive-password");
            });
        }
    }

    @Test
    void loginSuccessOptInAndSessionRejectionsWriteOnlyFixedFields() throws Exception {
        var dataSource = dataSource();
        try (var database = dataSource.getConnection()) {
            new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.H2).migrate();
            var store = new JdbcAuditTrailStore(dataSource);
            var identities = new JdbcIdentityStore(dataSource);
            var jwt = jwt();
            var user = identities.createUser(
                    "private-test-user",
                    "private@example.invalid",
                    null,
                    PasswordHasher.hash("test-login-password".toCharArray()),
                    false,
                    List.of());
            String token;
            long now = Instant.now().getEpochSecond();
            String expired = jwt.issueSessionToken(user.id(), Set.of(), now - 600, now - 300);
            try (var queue = new DataPlaneAuditService(
                            new AuditTrailService(store, identities), new DataPlaneAuditSettings(false));
                    var http = gateway(dataSource, identities, jwt, new SecurityAuditService(queue, true, true))) {
                var login = http.post(
                        "/auth/login",
                        null,
                        "{\"username\":\"private-test-user\",\"password\":\"test-login-password\"}");
                assertThat(login.statusCode()).isEqualTo(200);
                assertThat(login.headers().firstValue("cache-control")).contains("no-store");
                token = JSON.readTree(login.body()).path("access_token").asText();
                assertThat(http.get("/auth/sessions", token).statusCode()).isEqualTo(200);
                assertThat(http.post("/auth/logout", token, "{}").statusCode()).isEqualTo(204);
                for (String rejected : List.of(token, expired, "invalid-session-secret")) {
                    var response = http.get("/auth/sessions", rejected);
                    assertThat(response.statusCode()).isEqualTo(401);
                    assertThat(response.body()).isEqualTo("{\"detail\":\"Invalid session\"}");
                    assertThat(response.headers().firstValue("cache-control")).contains("no-store");
                }
            }

            var events = store.search(AuditQuery.latest(10));
            assertThat(events).hasSize(4);
            assertThat(events)
                    .filteredOn(AuditRecord::success)
                    .singleElement()
                    .extracting(AuditRecord::resourceName)
                    .isEqualTo("local_login");
            assertThat(events)
                    .filteredOn(event -> !event.success())
                    .extracting(AuditRecord::resourceName)
                    .containsExactly("local_session", "local_session", "local_session");
            assertThat(events.toString())
                    .doesNotContain(
                            token,
                            expired,
                            user.id(),
                            "private-test-user",
                            "private@example.invalid",
                            "test-login-password",
                            "invalid-session-secret");
        }
    }

    private static JdbcDataSource dataSource() {
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        return dataSource;
    }

    private static LocalJwtService jwt() {
        return new LocalJwtService(Optional.of("test-only-login-audit-signing-key"));
    }

    private static NettyHttp1TestServer gateway(
            JdbcDataSource dataSource, JdbcIdentityStore identities, LocalJwtService jwt, SecurityAuditService service)
            throws Exception {
        var router = new Router();
        new AuthApi(
                        identities,
                        jwt,
                        CleverConfig.fromSystem(),
                        new JdbcLoginProtectionStore(dataSource),
                        new LoginProtectionSettings(10, Duration.ofSeconds(60), Duration.ZERO),
                        new SessionTokenService(new JdbcSessionTokenStore(dataSource)))
                .register(router, service);
        return new NettyHttp1TestServer(router);
    }
}
