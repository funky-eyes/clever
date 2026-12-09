package icu.funkye.clever.llm;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.*;
import icu.funkye.clever.auth.*;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.*;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class LlmSecurityAuditHttpTest {
    @Test
    void configurationConflictRetainsResponseWithoutBecomingAuthorizationDenial() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (var db = new HikariDataSource(config);
                var transport = new ApacheLlmTransport(1, Duration.ofSeconds(3));
                var adapter = new OpenAiChatAdapter(
                        transport,
                        Duration.ofSeconds(3),
                        65536,
                        65536,
                        new PlatformRuntimeMetrics(),
                        new JdbcLlmUsageStore(db))) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var user = identities.createUser("audit-user", "private@example.invalid", null, "hash", false, List.of());
            var team = identities
                    .createTeam("audit-team", "", user.id(), List.of())
                    .id();
            var tokens = new JdbcApiTokenStore(db);
            var jwt = new LocalJwtService(Optional.of("test-only-llm-security-audit-signing-key"));
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    UUID.randomUUID().toString(),
                    user.id(),
                    "test",
                    Set.of("llm.invoke"),
                    Set.of(team),
                    false,
                    now,
                    now + 3600,
                    null);
            tokens.create(token);
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    tokens,
                    identities,
                    new SessionTokenService(new JdbcSessionTokenStore(db)));
            var failure = new AtomicReference<RuntimeException>(new LlmRegistry.Conflict());
            var store = new RejectedStore(failure);
            var auditStore = new JdbcAuditTrailStore(db);
            String correlation;
            try (var queue = new DataPlaneAuditService(
                    new AuditTrailService(auditStore, identities), new DataPlaneAuditSettings(false))) {
                var router = new Router();
                new OpenAiApi(
                                new LlmCallerAccess(auth, store, new UpstreamTargetPolicy(Set.of(), false)),
                                adapter,
                                65536,
                                65536,
                                null,
                                TelemetryTracer.disabled(),
                                new LlmChatGuardrails(),
                                null,
                                null,
                                new SecurityAuditService(queue, true, false))
                        .register(router);
                try (var http = new NettyHttp1TestServer(router)) {
                    String key = jwt.issueApiToken(token);
                    String prompt = "{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}";
                    var conflict = http.post("/v1/chat/completions", key, prompt);
                    assertThat(conflict.statusCode()).isEqualTo(403);
                    failure.set(new LlmCallerAccess.Denied());
                    var denied = http.post("/v1/chat/completions", key, prompt);
                    assertThat(denied.statusCode()).isEqualTo(403);
                    assertThat(denied.body()).isEqualTo(conflict.body());
                    correlation =
                            denied.headers().firstValue("x-clever-request-id").orElse(null);
                }
            }
            var events = auditStore.search(AuditQuery.latest(10));
            assertThat(events).singleElement().satisfies(event -> {
                assertThat(event.contextJson()).contains("access_denied");
                assertThat(event.userId()).isEqualTo(user.id());
                assertThat(event.correlationId()).isEqualTo(correlation);
                assertThat(event.toString()).doesNotContain(jwt.issueApiToken(token), "private@example.invalid");
            });
        }
    }

    private record RejectedStore(AtomicReference<RuntimeException> failure) implements LlmCallerStore {
        public void issue(ApiTokenRecord record, Set<String> modelIds) {
            throw new AssertionError();
        }

        public Settings settings(String tokenId) {
            throw new AssertionError();
        }

        public void update(ApiTokenRecord record, long version, Set<String> modelIds, Boolean suspended) {
            throw new AssertionError();
        }

        public List<Alias> discover(String tokenId, String team) {
            throw new AssertionError();
        }

        public LlmRegistry.Route resolveGranted(String tokenId, String team, String alias) {
            throw new AssertionError();
        }

        public List<LlmRegistry.Route> candidates(String tokenId, String team, String alias) {
            throw failure.get();
        }

        public <T> T dispatchGranted(
                String tokenId,
                LlmRegistry.Route route,
                UpstreamTargetPolicy targets,
                Recheck caller,
                LlmRegistry.Dispatch<T> send) {
            throw new AssertionError("No upstream dispatch allowed");
        }
    }
}
