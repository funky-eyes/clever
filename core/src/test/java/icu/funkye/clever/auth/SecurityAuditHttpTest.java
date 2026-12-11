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
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class SecurityAuditHttpTest {
    private static final JsonMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void successfulUsersHaveSearchableIdentitiesAndResponseCorrelation() throws Exception {
        var dataSource = dataSource();
        try (var database = dataSource.getConnection()) {
            new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.H2).migrate();
            var store = new JdbcAuditTrailStore(dataSource);
            var identities = new JdbcIdentityStore(dataSource);
            identities.ensureBuiltInRoles();
            var users = List.of(
                    identities.createUser(
                            "first-login",
                            "first@example.invalid",
                            null,
                            PasswordHasher.hash("first-password".toCharArray()),
                            false,
                            List.of()),
                    identities.createUser(
                            "second-login",
                            "second@example.invalid",
                            null,
                            PasswordHasher.hash("second-password".toCharArray()),
                            false,
                            List.of()));
            var correlations = new ArrayList<String>();
            var tokens = new ArrayList<String>();
            try (var queue = new DataPlaneAuditService(
                            new AuditTrailService(store, identities), new DataPlaneAuditSettings(false));
                    var http = gateway(dataSource, identities, jwt(), new SecurityAuditService(queue, true, true))) {
                for (var name : List.of("first", "second")) {
                    var response = http.post(
                            "/auth/login",
                            null,
                            "{\"username\":\"" + name + "-login\",\"password\":\"" + name + "-password\"}");
                    assertThat(response.statusCode()).isEqualTo(200);
                    correlations.add(
                            response.headers().firstValue("x-correlation-id").orElseThrow());
                    tokens.add(
                            JSON.readTree(response.body()).path("access_token").asText());
                }
            }
            for (int i = 0; i < users.size(); i++) {
                var events = store.search(
                        new AuditQuery(users.get(i).id(), null, "security_event", null, true, null, null, 10, 0));
                assertThat(events).singleElement().satisfies(event -> {
                    assertThat(event.userEmail()).isNull();
                    assertThat(event.requestPath()).isNull();
                });
                assertThat(events.getFirst().correlationId()).isEqualTo(correlations.get(i));
            }
            assertThat(correlations).doesNotHaveDuplicates();
            assertThat(store.search(AuditQuery.latest(10)).toString())
                    .doesNotContain(
                            "first-password",
                            "second-password",
                            "first-login",
                            "second-login",
                            "first@example.invalid",
                            "second@example.invalid",
                            tokens.get(0),
                            tokens.get(1));
        }
    }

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
    void lockedAndUnknownLoginsLookTheSameWhileAuditRecordsOneOutcomeEach() throws Exception {
        var db = dataSource();
        try (var connection = db.getConnection()) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var user = identities.createUser(
                    "locked-private-user",
                    null,
                    null,
                    PasswordHasher.hash("locked-private-password".toCharArray()),
                    false,
                    List.of());
            new JdbcLoginProtectionStore(db).recordFailure(user.id(), System.currentTimeMillis(), 1, 60_000);
            var store = new JdbcAuditTrailStore(db);
            try (var queue = new DataPlaneAuditService(
                            new AuditTrailService(store, identities), new DataPlaneAuditSettings(false));
                    var http = gateway(db, identities, jwt(), new SecurityAuditService(queue, true, false))) {
                var known = http.post(
                        "/auth/login",
                        null,
                        "{\"username\":\"locked-private-user\",\"password\":\"locked-private-password\"}");
                var unknown = http.post(
                        "/auth/login",
                        null,
                        "{\"username\":\"unknown-private-user\",\"password\":\"locked-private-password\"}");
                assertThat(known.statusCode()).isEqualTo(401);
                assertThat(unknown.statusCode()).isEqualTo(401);
                assertThat(known.body()).isEqualTo(unknown.body());
                assertThat(known.headers().firstValue("cache-control")).contains("no-store");
            }
            var events = store.search(new AuditQuery(null, null, "security_event", null, null, null, null, 10, 0));
            assertThat(events).hasSize(2);
            assertThat(events)
                    .filteredOn(event -> event.contextJson().contains("login_locked"))
                    .singleElement()
                    .satisfies(event -> assertThat(event.contextJson()).contains("rate_limit", "401"));
            assertThat(events)
                    .filteredOn(event -> event.contextJson().contains("credential_rejected"))
                    .hasSize(1);
            assertThat(events.toString())
                    .doesNotContain(
                            user.id(), "locked-private-user", "locked-private-password", "unknown-private-user");
        }
    }

    @Test
    void loginSuccessHasVerifiedSubjectWhileSessionRejectionsOmitIdentity() throws Exception {
        var dataSource = dataSource();
        try (var database = dataSource.getConnection()) {
            new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.H2).migrate();
            var store = new JdbcAuditTrailStore(dataSource);
            var identities = new JdbcIdentityStore(dataSource);
            identities.ensureBuiltInRoles();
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
            assertThat(events).filteredOn(AuditRecord::success).singleElement().satisfies(event -> {
                assertThat(event.resourceName()).isEqualTo("local_login");
                assertThat(event.userId()).isEqualTo(user.id());
            });
            assertThat(events)
                    .filteredOn(event -> !event.success())
                    .extracting(AuditRecord::resourceName)
                    .containsExactly("local_session", "local_session", "local_session");
            assertThat(events).filteredOn(event -> !event.success()).allSatisfy(event -> assertThat(event.userId())
                    .isNull());
            assertThat(events.toString())
                    .doesNotContain(
                            token,
                            expired,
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
