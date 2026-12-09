package icu.funkye.clever.a2a;

import icu.funkye.clever.audit.*;
import icu.funkye.clever.auth.*;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.*;
import icu.funkye.clever.routing.*;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

class A2AManagementAuditTest {
    private static final JsonMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void readAndMutationEventsRespectAuthorizationAndContainOnlyAllowlistedChanges() throws Exception {
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:audit_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        try {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var admin = identities.createUser("audit-admin", null, null, "hash", true, List.of());
            var viewer = identities.createUser("audit-viewer", null, null, "hash", false, List.of());
            var jwt = new LocalJwtService(Optional.of("management-audit-session-secret-for-testing"));
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
            var auth = new AuthService(CleverConfig.fromSystem(), jwt, new JdbcApiTokenStore(db), identities, sessions);
            long now = Instant.now().getEpochSecond();
            String adminToken = sessions.issue(jwt, admin.id(), null, admin.version(), now, now + 3600)
                    .token();
            String viewerToken = sessions.issue(jwt, viewer.id(), null, viewer.version(), now, now + 3600)
                    .token();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var agents = new JdbcA2AAgentStore(db, cipher);
            var events = new CapturingStore();
            var audit = new AuditTrailService(events, identities, PlatformRuntimeMetrics.disabled(), true);
            Router router = router(auth, identities, agents, audit);

            String body =
                    """
                    {"name":"audit-agent","endpoint_url":"http://127.0.0.1/agent?token=endpoint-secret",
                     "visibility":"private","timeout_ms":2000,"description":"private-description",
                     "auth_type":"bearer","auth_config":{"token":"secret-token"}}
                    """;
            GatewayResponse created = call(router, "POST", "/a2a", adminToken, body);
            assertThat(created.status()).isEqualTo(201);
            String id = JSON.readTree(created.body()).path("id").asText();
            AuditRecord create = events.last();
            assertThat(create.action()).isEqualTo(AuditAction.CREATE);
            assertThat(create.userId()).isEqualTo(admin.id());
            assertThat(create.resourceId()).isEqualTo(id);
            assertThat(create.success()).isTrue();
            assertThat(create.contextJson())
                    .contains("\"after\"", "\"enabled\":true", "\"timeout_ms\":2000")
                    .doesNotContain("secret-token", "endpoint-secret", "private-description");

            assertThat(call(router, "GET", "/a2a/" + id, viewerToken, "").status())
                    .isEqualTo(404);
            AuditRecord deniedRead = events.last();
            assertThat(deniedRead.action()).isEqualTo(AuditAction.READ);
            assertThat(deniedRead.userId()).isEqualTo(viewer.id());
            assertThat(deniedRead.success()).isFalse();
            assertThat(deniedRead.errorMessage()).isEqualTo("HTTP 404");
            assertThat(call(router, "POST", "/a2a", viewerToken, body).status()).isEqualTo(403);
            assertThat(events.last().success()).isFalse();
            assertThat(events.last().contextJson()).doesNotContain("secret-token", "private-description");
            assertThat(call(router, "GET", "/a2a/" + id, adminToken, "").status())
                    .isEqualTo(200);
            assertThat(events.last().action()).isEqualTo(AuditAction.READ);
            assertThat(events.last().success()).isTrue();

            assertThat(call(
                                    router,
                                    "PUT",
                                    "/a2a/" + id,
                                    adminToken,
                                    "{\"version\":0,\"enabled\":false,\"auth_config\":{\"token\":\"rotated-secret\"}}")
                            .status())
                    .isEqualTo(200);
            AuditRecord changed = events.last();
            assertThat(changed.contextJson())
                    .contains("\"before\"", "\"after\"", "\"tracked_fields_changed\":true")
                    .doesNotContain("secret-token", "rotated-secret", "endpoint-secret");
            assertThat(call(router, "PUT", "/a2a/" + id, adminToken, "{\"version\":0}")
                            .status())
                    .isEqualTo(409);
            assertThat(events.last().success()).isFalse();
            assertThat(events.last().contextJson()).doesNotContain("\"change\"");
            assertThat(call(router, "PUT", "/a2a/" + id, adminToken, "{\"version\":1}")
                            .status())
                    .isEqualTo(200);
            assertThat(events.last().contextJson()).contains("\"tracked_fields_changed\":false");
            assertThat(call(router, "DELETE", "/a2a/" + id, adminToken, "").status())
                    .isEqualTo(200);
            assertThat(events.last().action()).isEqualTo(AuditAction.DELETE);
            assertThat(events.last().contextJson()).contains("\"before\"").doesNotContain("\"after\"");

            int count = events.records.size();
            Router noReads = router(
                    auth,
                    identities,
                    agents,
                    new AuditTrailService(events, identities, PlatformRuntimeMetrics.disabled(), false));
            assertThat(call(noReads, "GET", "/a2a", adminToken, "").status()).isEqualTo(200);
            assertThat(events.records).hasSize(count);
            events.fail = true;
            assertThat(call(router, "POST", "/a2a", adminToken, body).status()).isEqualTo(201);
            assertThat(agents.findByName("audit-agent")).isPresent();
        } finally {
            try (var connection = db.getConnection();
                    var statement = connection.createStatement()) {
                statement.execute("SHUTDOWN");
            }
        }
    }

    private static Router router(
            AuthService auth, IdentityStore identities, A2AAgentStore agents, AuditTrailService audit) {
        Router router = new Router();
        new A2AManagementApi(
                        agents,
                        null,
                        auth,
                        identities,
                        null,
                        new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                        null,
                        audit)
                .register(router);
        return router;
    }

    private static GatewayResponse call(Router router, String method, String path, String token, String body)
            throws Exception {
        var match = router.lookup(method, path);
        var request = new GatewayRequest(
                method,
                path,
                null,
                Map.of("content-type", List.of("application/json"), "authorization", List.of("Bearer " + token)),
                body.getBytes(StandardCharsets.UTF_8),
                null);
        return match.handler().handle(request.withPathParams(match.pathParams()));
    }

    private static final class CapturingStore implements AuditTrailStore {
        private final List<AuditRecord> records = new ArrayList<>();
        private boolean fail;

        public void append(AuditRecord record) {
            if (fail) throw new IllegalStateException("audit unavailable");
            records.add(record);
        }

        public Optional<AuditRecord> get(String id) {
            return Optional.empty();
        }

        public List<AuditRecord> search(AuditQuery query) {
            return List.copyOf(records);
        }

        private AuditRecord last() {
            return records.getLast();
        }
    }
}
