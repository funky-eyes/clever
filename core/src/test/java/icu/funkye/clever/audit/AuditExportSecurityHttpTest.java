package icu.funkye.clever.audit;

import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.server.NettyHttp1TestServer;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class AuditExportSecurityHttpTest {
    @Test
    void securityExportRequiresGlobalAccessOnEveryPageAndPreservesClassifiedDecisions() throws Exception {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        try (var database = db.getConnection()) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var admin = identities.createUser("exporter", null, null, "hash", true, List.of());
            var owner = identities.createUser("owner", null, null, "hash", false, List.of());
            identities.createTeam("private", "", owner.id(), List.of());
            var jwt = new LocalJwtService(Optional.of("audit-export-test-only-long-signing-key"));
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
            var auth = new AuthService(CleverConfig.fromSystem(), jwt, new JdbcApiTokenStore(db), identities, sessions);
            long now = Instant.now().getEpochSecond();
            var session = sessions.issue(jwt, admin.id(), null, admin.version(), now, now + 600);
            var team = sessions.issue(jwt, owner.id(), null, owner.version(), now, now + 600)
                    .token();

            var store = new JdbcAuditTrailStore(db);
            var audit = new AuditTrailService(store, identities);
            try (var queue = new DataPlaneAuditService(audit, new DataPlaneAuditSettings(false))) {
                var security = new SecurityAuditService(queue, true, false);
                security.record(
                        SecurityAuditService.Operation.LLM,
                        SecurityAuditService.Outcome.CREDENTIAL_REJECTED,
                        "unverified",
                        null);
                security.record(SecurityAuditService.Operation.MCP, SecurityAuditService.Outcome.ACCESS_DENIED);
            }

            long to = System.currentTimeMillis();
            var router = new Router();
            new AuditApi(auth, store, audit, () -> to + 1).register(router);
            var json = JsonMapper.builderWithJackson2Defaults().build();
            String path = "/audit/export?from=0&to=" + to + "&resource_type=security_event&limit=1";
            try (var gateway = new NettyHttp1TestServer(router)) {
                assertThat(gateway.get(path, null).statusCode()).isEqualTo(401);
                assertThat(gateway.get(path, team).statusCode()).isEqualTo(403);
                var response = gateway.get(path, session.token());
                assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
                var first = json.readTree(response.body());
                assertThat(first.path("schema").asText()).isEqualTo("clever.audit.export.v1");
                assertThat(first.path("order").asText()).isEqualTo("timestamp_asc_id_asc");
                assertThat(first.path("snapshot_to").longValue()).isEqualTo(to);
                var cursor = first.path("next_cursor");
                String next = path + "&after_timestamp="
                        + cursor.path("after_timestamp").longValue() + "&after_id="
                        + cursor.path("after_id").asText();
                assertThat(gateway.get(next, team).statusCode()).isEqualTo(403);
                var continuation = gateway.get(next, session.token());
                assertThat(continuation.statusCode()).isEqualTo(200);
                var second = json.readTree(continuation.body());
                assertThat(second.path("has_more").booleanValue()).isFalse();
                assertThat(second.path("next_cursor").isNull()).isTrue();
                var rows = List.of(first.at("/items/0"), second.at("/items/0"));
                assertThat(rows).allSatisfy(row -> {
                    assertThat(row.path("action").asText()).isEqualTo("access");
                    assertThat(row.path("resource_type").asText()).isEqualTo("security_event");
                    assertThat(row.path("success").booleanValue()).isFalse();
                    assertThat(row.path("requires_review").isBoolean()).isTrue();
                    assertThat(row.toString()).doesNotContain("unverified", session.token(), team);
                });
                assertThat(rows)
                        .extracting(row -> row.path("resource_name").asText() + "/"
                                + row.at("/context/category").asText() + "/"
                                + row.at("/context/reason").asText())
                        .containsExactlyInAnyOrder(
                                "llm/authentication/credential_rejected", "mcp/authorization/access_denied");
                sessions.revokeActive(jwt.verify(session.token()));
                assertThat(gateway.get(next, session.token()).statusCode()).isEqualTo(401);
            }
        }
    }
}
