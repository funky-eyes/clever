package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditQuery;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.auth.*;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.*;
import icu.funkye.clever.persistence.jdbc.*;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.net.http.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LlmCallerAccessContractTest {
    private static final JsonMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final LocalJwtService JWT =
            new LocalJwtService(Optional.of("test-only-llm-caller-authorization-contract"));
    private static final UpstreamTargetPolicy POLICY = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);

    @Test
    void reviewChecksAllAuthorizedRegistrationsButIgnoresLiveHealth() {
        var primary = new LlmRegistry.Route(
                "team", "chat", "model", 1, "primary", 2, "https://primary.example.org", 0, "openai");
        var target = new LlmHealthStore.Target("model", 1, "backup", 3, new LlmHealthPolicy(3, 30_000));
        var backup = new LlmRegistry.Route(
                        "team", "chat", "model", 1, "backup", 3, "https://backup.example.org", 1, "openai")
                .withHealth(new LlmHealthStore.Candidate(target, LlmHealthStore.Phase.HEALTHY));
        var grants = List.of(primary, backup);
        OpenAiApi.requireReviewRoutes(
                grants,
                List.of(
                        primary,
                        backup.withHealth(new LlmHealthStore.Candidate(
                                target, LlmHealthStore.Phase.COOLDOWN, new LlmHealthStore.BackgroundStatus(503, 45)))));
        var rotated = new LlmRegistry.Route(
                        "team", "chat", "model", 1, "backup", 4, "https://backup.example.org", 1, "openai")
                .withHealth(backup.health());
        var reconfigured = backup.withHealth(new LlmHealthStore.Candidate(
                new LlmHealthStore.Target("model", 1, "backup", 3, new LlmHealthPolicy(4, 30_000)),
                LlmHealthStore.Phase.HEALTHY));
        for (var altered : List.of(
                List.of(primary),
                List.of(primary, rotated),
                List.of(backup, primary),
                List.of(primary, reconfigured))) {
            assertThatThrownBy(() -> OpenAiApi.requireReviewRoutes(grants, altered))
                    .isInstanceOf(LlmCallerAccess.Denied.class);
        }
    }

    @Test
    void h2() throws Exception {
        exercise(StandardDatabaseDialect.H2, "jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
    }

    @Test
    void postgres() throws Exception {
        external(StandardDatabaseDialect.POSTGRESQL, "POSTGRES");
    }

    @Test
    void mysql() throws Exception {
        external(StandardDatabaseDialect.MYSQL, "MYSQL");
    }

    private static void external(StandardDatabaseDialect dialect, String name) throws Exception {
        String prefix = "CLEVER_TEST_" + name + "_";
        String url = System.getenv(prefix + "URL");
        assumeTrue(url != null && !url.isBlank());
        exercise(dialect, url, System.getenv(prefix + "USER"), System.getenv(prefix + "PASSWORD"));
    }

    private static void exercise(StandardDatabaseDialect dialect, String url, String user, String password)
            throws Exception {
        HikariConfig pool = new HikariConfig();
        pool.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
        pool.setJdbcUrl(url);
        pool.setUsername(user);
        pool.setPassword(password);
        pool.setMaximumPoolSize(2);
        try (var primary = new HikariDataSource(pool);
                var second = new HikariDataSource(pool);
                var http = HttpClient.newHttpClient()) {
            new JdbcSchemaMigrator(primary, dialect).migrate();
            var writer = stores(primary, dialect);
            var reader = stores(second, dialect);
            var registry = writer.require(LlmRegistry.class);
            var grants = writer.require(LlmCallerStore.class);
            var identities = new JdbcIdentityStore(primary);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("caller-" + id(), null, null, "hash", false, List.of());
            var team = identities
                    .createTeam("llm-" + id(), "", owner.id(), List.of())
                    .id();
            var other =
                    identities.createTeam("other-" + id(), "", null, List.of()).id();
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(primary));
            long now = Instant.now().getEpochSecond();
            var session = sessions.issue(JWT, owner.id(), null, owner.version(), now, now + 3600)
                    .token();
            var tokens = new JdbcApiTokenStore(primary);
            var router = new Router();
            var auditStore = new JdbcAuditTrailStore(primary);
            new TokenApi(auth(primary), tokens, JWT, new AuditTrailService(auditStore, identities), grants)
                    .register(router);
            var caller = new LlmCallerAccess(auth(second), reader.require(LlmCallerStore.class), POLICY);
            var called = new AtomicInteger();
            var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            upstream.createContext("/v1", ex -> {
                try (ex) {
                    called.incrementAndGet();
                    boolean valid = List.of("Bearer provider-test-only")
                            .equals(ex.getRequestHeaders().get("Authorization"));
                    ex.sendResponseHeaders(valid ? 204 : 403, -1);
                }
            });
            upstream.start();
            try (var netty = new NettyHttp1TestServer(router)) {
                String endpoint = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1";
                var catalogAdmin = identities.createUser("catalog-" + id(), null, null, "hash", false, List.of());
                identities.assignRole(catalogAdmin.id(), "platform_admin", RoleCatalog.Scope.GLOBAL, null);
                String catalogSession = sessions.issue(
                                JWT, catalogAdmin.id(), null, catalogAdmin.version(), now, now + 3600)
                        .token();
                var platformProvider = new LlmRegistry.Provider(
                        id(), LlmRegistry.PLATFORM, "provider-" + id(), endpoint, "openai", true, true, 0);
                registry.createProvider(platformProvider, "provider-test-only");
                var platformModel = model(LlmRegistry.PLATFORM, platformProvider.id(), "platform-" + id());
                registry.createModel(platformModel);
                var platformPayload = JSON.createObjectNode().put("name", "platform-client-" + id());
                platformPayload.putArray("teams");
                platformPayload.putArray("permissions").add("llm.invoke");
                platformPayload.putArray("allowed_model_ids").add(platformModel.id());
                assertThat(netty.post("/tokens", session, platformPayload.toString())
                                .statusCode())
                        .isEqualTo(403);
                var platformKey = issue(netty, catalogSession, platformPayload.toString());
                var platformRequest = request(platformKey.bearer());
                var quotas = writer.require(LlmQuotaStore.class);
                var limits = new LlmQuotaStore.Limits(10L, null, null, null);
                quotas.replace(LlmRegistry.PLATFORM, LlmQuotaStore.Scope.CALLER, platformKey.id(), 0, limits);
                assertThat(quotas.get(LlmRegistry.PLATFORM, LlmQuotaStore.Scope.CALLER, platformKey.id())
                                .limits())
                        .isEqualTo(limits);
                assertThat(caller.discover(platformRequest))
                        .containsExactly(new LlmCallerStore.Alias(platformModel.id(), platformModel.name()));
                String platformResult =
                        caller.invoke(platformRequest, platformModel.name(), (credential, m, adapter, uri, key) -> {
                            assertThat(m.id()).isEqualTo(platformModel.id());
                            assertThat(key).isEqualTo("provider-test-only");
                            var usage = writer.require(LlmUsageStore.class);
                            assertThat(usage.begin(
                                            new LlmUsageStore.Key(id(), 1),
                                            credential,
                                            m,
                                            false,
                                            System.currentTimeMillis()))
                                    .isTrue();
                            return credential;
                        });
                assertThat(platformResult).isEqualTo(platformKey.id());
                var platformUri =
                        netty.get("/tokens/" + platformKey.id(), catalogSession).uri();
                var scopedCatalogSession = sessions.issue(
                                JWT, catalogAdmin.id(), Set.of(team), catalogAdmin.version(), now, now + 3600)
                        .token();
                patch(http, platformUri, scopedCatalogSession, "{\"version\":0,\"suspended\":true}", 403);
                patch(http, platformUri, catalogSession, "{\"version\":0,\"suspended\":true}", 204);
                assertThatThrownBy(() -> caller.discover(platformRequest)).isInstanceOf(AuthenticationException.class);
                patch(http, platformUri, catalogSession, "{\"version\":1,\"suspended\":false}", 204);
                assertThat(caller.discover(platformRequest)).hasSize(1);
                assertThat(quotas.get(LlmRegistry.PLATFORM, LlmQuotaStore.Scope.CALLER, platformKey.id())
                                .limits())
                        .isEqualTo(limits);
                try (var connection = primary.getConnection();
                        var statement = connection.prepareStatement(
                                "DELETE FROM clever_user_role WHERE user_id=? AND role_name='platform_admin'")) {
                    statement.setString(1, catalogAdmin.id());
                    statement.executeUpdate();
                }
                assertThatThrownBy(() -> caller.discover(platformRequest)).isInstanceOf(AuthenticationException.class);
                identities.assignRole(catalogAdmin.id(), "platform_admin", RoleCatalog.Scope.GLOBAL, null);
                registry.deleteModel(LlmRegistry.PLATFORM, platformModel.id(), 0);
                assertThat(caller.discover(platformRequest)).isEmpty();
                assertThatThrownBy(() -> caller.invoke(platformRequest, platformModel.name(), (c, m, a, u, k) -> c))
                        .isInstanceOf(LlmCallerAccess.Denied.class);
                var enabled = new LlmRegistry.Provider(id(), team, "provider", endpoint, "openai", true, true, 0);
                registry.createProvider(enabled, "provider-test-only");
                var model = model(team, enabled.id(), "chat");
                registry.createModel(model);
                var hidden = model(team, enabled.id(), "hidden");
                registry.createModel(hidden);
                var outside = new LlmRegistry.Provider(id(), other, "other", endpoint, "openai", true, true, 0);
                registry.createProvider(outside, "other-key");
                var foreign = model(other, outside.id(), "chat");
                registry.createModel(foreign);
                String name = "client-" + id();
                // A failed multi-grant issue rolls back the token too. The same label can be retried.
                assertThat(netty.post("/tokens", session, payload(name, team, "llm.invoke", model.id(), foreign.id()))
                                .statusCode())
                        .isEqualTo(400);
                assertThat(tokens.list(owner.id(), false)).isEmpty();
                var denied = netty.post("/tokens", session, payload(name, team, "llm.read", model.id()));
                assertThat(denied.statusCode()).isEqualTo(400);
                String body = payload(name, team, "llm.invoke", model.id());
                assertThat(netty.post("/tokens", session, body.replace(model.id(), "*"))
                                .statusCode())
                        .isEqualTo(400);
                assertThat(netty.post("/tokens", session, payload(name, team, "llm.invoke", model.id(), model.id()))
                                .statusCode())
                        .isEqualTo(400);
                String cross = payload(name, other, "llm.invoke", foreign.id());
                assertThat(netty.post("/tokens", session, cross).statusCode()).isEqualTo(403);
                var issued = issue(netty, session, body);
                var metadata = netty.get("/tokens/" + issued.id(), session);
                assertThat(metadata.body()).doesNotContain("access_token", issued.bearer());
                assertThat(JSON.readTree(metadata.body())
                                .get("allowed_model_ids")
                                .get(0)
                                .asText())
                        .isEqualTo(model.id());
                assertThat(netty.post("/tokens", issued.bearer(), body).statusCode())
                        .isEqualTo(403);
                var req = request(issued.bearer());
                assertThat(caller.discover(req)).containsExactly(new LlmCallerStore.Alias(model.id(), "chat"));
                LlmCallerAccess.Dispatch<String> send = (credential, m, adapter, uri, key) -> {
                    assertThat(second.getHikariPoolMXBean().getActiveConnections())
                            .isZero();
                    assertThat(m.id()).isEqualTo(model.id());
                    int status = http.send(
                                    HttpRequest.newBuilder(uri)
                                            .header("Authorization", "Bearer " + key)
                                            .build(),
                                    HttpResponse.BodyHandlers.discarding())
                            .statusCode();
                    assertThat(status).isEqualTo(204);
                    return credential;
                };
                assertThat(caller.invoke(req, "chat", send)).isEqualTo(issued.id());
                assertThatThrownBy(() -> caller.invoke(req, "hidden", send)).isInstanceOf(LlmCallerAccess.Denied.class);
                assertThatThrownBy(() -> caller.invoke(req, "CHAT", send)).isInstanceOf(LlmCallerAccess.Denied.class);
                for (var unauthorized : List.of(
                        request(null),
                        request("malformed"),
                        request(session),
                        withHeaders(Map.of("Authorization", List.of("Bearer " + issued.bearer(), "Bearer " + session))),
                        withHeaders(Map.of(
                                "authorization",
                                List.of("Bearer " + issued.bearer()),
                                AuthService.WORKLOAD_AUTHORIZATION_HEADER,
                                List.of("x"))))) {
                    assertThatThrownBy(() -> caller.invoke(unauthorized, "chat", send))
                            .isInstanceOf(AuthenticationException.class);
                }
                var expired = new ApiTokenRecord(
                        id(),
                        owner.id(),
                        "expired",
                        Set.of("llm.invoke"),
                        Set.of(team),
                        false,
                        now - 300,
                        now - 60,
                        null);
                grants.issue(expired, Set.of(model.id()));
                assertThatThrownBy(() -> caller.invoke(request(JWT.issueApiToken(expired)), "chat", send))
                        .isInstanceOf(AuthenticationException.class);
                var empty = issue(netty, session, payload("empty-" + id(), team, "llm.invoke"));
                assertThat(caller.discover(request(empty.bearer()))).isEmpty();
                assertThatThrownBy(() -> caller.invoke(request(empty.bearer()), "chat", send))
                        .isInstanceOf(LlmCallerAccess.Denied.class);
                var noPermission = issue(netty, session, payload("read-" + id(), team, "llm.read"));
                assertThatThrownBy(() -> caller.discover(request(noPermission.bearer())))
                        .isInstanceOf(LlmCallerAccess.Denied.class);
                var disabled = new LlmRegistry.Model(model.id(), team, "chat", enabled.id(), "native", false, 0);
                registry.updateModel(disabled);
                assertThat(caller.discover(req)).isEmpty();
                assertThatThrownBy(() -> caller.invoke(req, "chat", send)).isInstanceOf(LlmCallerAccess.Denied.class);
                registry.updateModel(new LlmRegistry.Model(model.id(), team, "chat", enabled.id(), "native", true, 1));
                var replacement = issue(netty, session, payload("replacement-" + id(), team, "llm.invoke", model.id()));
                var grantReader = reader.require(LlmCallerStore.class);
                var selected = grantReader.resolveGranted(issued.id(), team, "chat");
                var tokenUri = metadata.uri();
                assertThat(JSON.readTree(metadata.body()).path("version").intValue())
                        .isZero();
                patch(http, tokenUri, null, "{\"version\":0,\"suspended\":true}", 401);
                patch(http, tokenUri, issued.bearer(), "{\"version\":0,\"suspended\":true}", 403);
                patch(http, tokenUri, session, "{\"version\":0,\"suspended\":true,\"suspended\":false}", 400);
                patch(http, tokenUri, session, "{\"version\":0,\"suspended\":null}", 400);
                patch(
                        http,
                        tokenUri,
                        session,
                        "{\"version\":0,\"suspended\":true,\"allowed_model_ids\":[\"" + model.id() + "\",\""
                                + foreign.id() + "\"]}",
                        400);
                assertThat(grantReader.settings(issued.id()))
                        .isEqualTo(new LlmCallerStore.Settings(0, false, null, List.of(model.id())));
                // Remove a grant from another replica after route selection and before the last SQL read.
                assertThatThrownBy(() -> grantReader.dispatchGranted(
                                issued.id(),
                                selected,
                                POLICY,
                                () -> patch(http, tokenUri, session, "{\"version\":0,\"allowed_model_ids\":[]}", 204),
                                (m, a, u, k) -> send.send(issued.id(), m, a, u, k)))
                        .isInstanceOf(LlmRegistry.Conflict.class);
                assertThat(caller.discover(req)).isEmpty();
                assertThatThrownBy(() -> caller.invoke(req, "chat", send)).isInstanceOf(LlmCallerAccess.Denied.class);
                patch(http, tokenUri, session, "{\"version\":0,\"suspended\":true}", 409);

                patch(http, tokenUri, session, "{\"version\":1,\"allowed_model_ids\":[\"" + model.id() + "\"]}", 204);
                var routeBeforeSuspend = grantReader.resolveGranted(issued.id(), team, "chat");
                assertThatThrownBy(() -> grantReader.dispatchGranted(
                                issued.id(),
                                routeBeforeSuspend,
                                POLICY,
                                () -> patch(http, tokenUri, session, "{\"version\":2,\"suspended\":true}", 204),
                                (m, a, u, k) -> send.send(issued.id(), m, a, u, k)))
                        .isInstanceOf(LlmRegistry.Conflict.class);
                assertThat(caller.discover(request(replacement.bearer()))).hasSize(1);
                assertThatThrownBy(() -> caller.discover(req)).isInstanceOf(AuthenticationException.class);
                assertThatThrownBy(() -> caller.invoke(req, "chat", send)).isInstanceOf(AuthenticationException.class);
                assertThatThrownBy(() -> auth(second).authenticate(req)).isInstanceOf(AuthenticationException.class);
                var snapshotLoader = new JdbcAuthenticationSnapshotLoader(second);
                var claims = JWT.verify(issued.bearer());
                var pausedSnapshot = snapshotLoader.load();
                assertThatThrownBy(() -> pausedSnapshot.authenticate(claims, now, false))
                        .isInstanceOf(AuthenticationException.class);
                var suspended = netty.get("/tokens/" + issued.id(), session);
                assertThat(suspended.body()).doesNotContain("access_token", issued.bearer());
                var detail = JSON.readTree(suspended.body());
                assertThat(detail.path("suspended").booleanValue()).isTrue();
                assertThat(detail.path("is_active").booleanValue()).isFalse();
                assertThat(detail.path("is_revoked").booleanValue()).isFalse();
                assertThat(called.get()).isEqualTo(1);

                patch(http, tokenUri, session, "{\"version\":3,\"suspended\":false}", 204);
                assertThat(snapshotLoader
                                .load()
                                .authenticate(claims, now, false)
                                .subject())
                        .isEqualTo(owner.id());
                assertThat(caller.invoke(req, "chat", send)).isEqualTo(issued.id());
                var finalRoute = grantReader.resolveGranted(issued.id(), team, "chat");
                var deletion = HttpRequest.newBuilder(tokenUri)
                        .header("Authorization", "Bearer " + session)
                        .DELETE()
                        .build();
                // Revoke between route selection and the last SQL read, from a different pool.
                assertThatThrownBy(() -> grantReader.dispatchGranted(
                                issued.id(),
                                finalRoute,
                                POLICY,
                                () -> {
                                    var result = http.send(deletion, HttpResponse.BodyHandlers.discarding());
                                    assertThat(result.statusCode()).isEqualTo(204);
                                    assertThat(result.headers().firstValue("cache-control"))
                                            .contains("no-store");
                                },
                                (m, a, u, k) -> send.send(issued.id(), m, a, u, k)))
                        .isInstanceOf(LlmRegistry.Conflict.class);
                assertThatThrownBy(() -> caller.discover(req)).isInstanceOf(AuthenticationException.class);
                assertThatThrownBy(() -> caller.invoke(req, "chat", send)).isInstanceOf(AuthenticationException.class);
                patch(http, tokenUri, session, "{\"version\":4,\"suspended\":false}", 409);
                assertThat(caller.invoke(request(replacement.bearer()), "chat", send))
                        .isEqualTo(replacement.id());
                assertThat(identities.removeTeamMember(team, owner.id())).isTrue();
                assertThatThrownBy(() -> caller.invoke(request(replacement.bearer()), "chat", send))
                        .isInstanceOf(AuthenticationException.class);
                identities.addTeamMembers(team, List.of(new MemberSeed(owner.id(), "developer")));
                var standby = new LlmRegistry.Provider(id(), team, "standby", endpoint, "openai", true, true, 0);
                registry.createProvider(standby, "standby-key");
                var fallback = new LlmRegistry.Target(standby.id(), "backup-native");
                registry.replaceFallbacks(team, model.id(), 2, List.of(fallback));
                assertThat(grantReader.candidates(replacement.id(), team, "chat"))
                        .extracting(LlmRegistry.Route::providerId)
                        .containsExactly(enabled.id(), standby.id());
                assertThatThrownBy(() -> registry.replaceFallbacks(
                                team, model.id(), 3, List.of(new LlmRegistry.Target(outside.id(), "foreign"))))
                        .isInstanceOf(LlmRegistry.Conflict.class);
                assertThat(registry.fallbacks(team, model.id()))
                        .isEqualTo(new LlmRegistry.Fallbacks(3, List.of(fallback)));
                assertThatThrownBy(() -> registry.deleteProvider(team, standby.id(), 0))
                        .isInstanceOf(LlmRegistry.Conflict.class);
                assertThatThrownBy(() -> registry.updateModel(new LlmRegistry.Model(
                                model.id(), team, "chat", standby.id(), "backup-native", true, 3)))
                        .isInstanceOf(LlmRegistry.Conflict.class);
                var weightedTarget = new LlmRegistry.Target(standby.id(), "backup-native", 3);
                var strategy = LlmRegistry.RoutingStrategy.CONSISTENT_HASH;
                var retry = new LlmRetryPolicy(1, 1, 25, Set.of(429, 503), 1500);
                var health = new LlmHealthPolicy(1, 1000);
                registry.replaceFallbacks(
                        team,
                        model.id(),
                        new LlmRegistry.Fallbacks(3, List.of(weightedTarget), strategy, 2, retry, health));
                var replicaRegistry = reader.require(LlmRegistry.class);
                assertThat(replicaRegistry.fallbacks(team, model.id()))
                        .isEqualTo(new LlmRegistry.Fallbacks(4, List.of(weightedTarget), strategy, 2, retry, health));
                var weighted = grantReader.candidates(replacement.id(), team, "chat");
                assertThat(weighted).extracting(LlmRegistry.Route::weight).containsExactly(2, 3);
                assertThat(weighted).extracting(LlmRegistry.Route::strategy).containsOnly(strategy);
                assertThat(weighted).extracting(LlmRegistry.Route::retryPolicy).containsOnly(retry);
                var target = weighted.getFirst().health().target();
                var firstPermit = grants.healthStore().acquire(target, 5000);
                var inFlight = grantReader.healthStore().acquire(target, 5000);
                assertThat(firstPermit).isNotNull();
                assertThat(inFlight).isNotNull();
                grants.healthStore().observe(firstPermit, LlmHealthStore.Outcome.FAILURE);
                grantReader.healthStore().observe(inFlight, LlmHealthStore.Outcome.SUCCESS);
                assertThat(replicaRegistry.targetHealth(team, "chat", 4))
                        .containsExactly(
                                new LlmHealthStore.Status(enabled.id(), LlmHealthStore.Phase.COOLDOWN),
                                new LlmHealthStore.Status(standby.id(), LlmHealthStore.Phase.HEALTHY));
                assertThat(grantReader.healthStore().acquire(target, 5000)).isNull();
                Thread.sleep(1050);
                var recovery = grantReader.healthStore().acquire(target, 5000);
                assertThat(recovery).isNotNull();
                assertThat(recovery.recoveryId()).isNotNull();
                assertThat(grants.healthStore().acquire(target, 5000)).isNull();
                grantReader.healthStore().observe(recovery, LlmHealthStore.Outcome.NEUTRAL);
                var replacementRecovery = grants.healthStore().acquire(target, 5000);
                assertThat(replacementRecovery).isNotNull();
                assertThat(replacementRecovery.recoveryId()).isNotEqualTo(recovery.recoveryId());
                grantReader.healthStore().observe(recovery, LlmHealthStore.Outcome.FAILURE);
                assertThat(grantReader.healthStore().acquire(target, 5000)).isNull();
                grants.healthStore().observe(replacementRecovery, LlmHealthStore.Outcome.SUCCESS);
                assertThat(registry.targetHealth(team, "chat", 4))
                        .extracting(LlmHealthStore.Status::phase)
                        .containsOnly(LlmHealthStore.Phase.HEALTHY);
                var checked = model(team, enabled.id(), "background-check");
                registry.createModel(checked);
                var background = new LlmHealthPolicy(2, 1000, new LlmHealthPolicy.Background(60, 3));
                registry.replaceFallbacks(
                        team,
                        checked.id(),
                        new LlmRegistry.Fallbacks(
                                0,
                                List.of(),
                                LlmRegistry.RoutingStrategy.FAILOVER,
                                1,
                                LlmRetryPolicy.DEFAULT,
                                background));
                var probe = replicaRegistry.dueBackgroundHealthTargets(4).stream()
                        .filter(route -> checked.id().equals(route.modelId()))
                        .findFirst()
                        .orElseThrow()
                        .health()
                        .target();
                var active = grants.healthStore().claimBackground(probe);
                assertThat(active).isNotNull();
                assertThat(grantReader.healthStore().claimBackground(probe)).isNull();
                assertThat(grantReader.healthStore().backgroundLeaseCurrent(active))
                        .isTrue();
                grantReader.healthStore().observeBackground(active, LlmHealthStore.BackgroundOutcome.FAILURE, 503);
                assertThat(replicaRegistry.targetHealth(team, checked.name(), 1))
                        .singleElement()
                        .satisfies(result -> {
                            assertThat(result.phase()).isEqualTo(LlmHealthStore.Phase.UNHEALTHY);
                            assertThat(result.background().statusCode()).isEqualTo(503);
                        });
                assertThat(grants.healthStore().acquire(probe, 5000)).isNull();
                assertThat(grantReader.healthStore().backgroundLeaseCurrent(active))
                        .isFalse();
                registry.deleteModel(team, checked.id(), 1);
                registry.deleteModel(team, model.id(), 4);
                registry.deleteProvider(team, standby.id(), 0);
                registry.createModel(model(team, enabled.id(), "chat"));
                assertThat(caller.discover(request(replacement.bearer()))).isEmpty();
                assertThatThrownBy(() -> caller.invoke(request(replacement.bearer()), "chat", send))
                        .isInstanceOf(LlmCallerAccess.Denied.class);
                assertDedicatedTargets(registry, caller, netty, session, team, endpoint);
                assertThat(identities.removeTeamMember(team, owner.id())).isTrue();
                assertThatThrownBy(() -> caller.discover(request(replacement.bearer())))
                        .isInstanceOf(AuthenticationException.class);
                assertThat(called.get()).isEqualTo(3);
                var updates = auditStore.search(AuditQuery.latest(100)).stream()
                        .filter(record -> record.action() == AuditAction.UPDATE
                                && issued.id().equals(record.resourceId()))
                        .toList();
                assertThat(updates).anyMatch(record -> record.success() && "PATCH".equals(record.requestMethod()));
                assertThat(updates)
                        .anyMatch(record ->
                                !record.success() && record.contextJson().contains("409"));
                assertThat(updates.toString()).doesNotContain(issued.bearer(), session);
            } finally {
                upstream.stop(0);
            }
            assertThat(primary.getHikariPoolMXBean().getActiveConnections()).isZero();
            assertThat(second.getHikariPoolMXBean().getActiveConnections()).isZero();
        }
    }

    private static void assertDedicatedTargets(
            LlmRegistry registry,
            LlmCallerAccess caller,
            NettyHttp1TestServer http,
            String session,
            String team,
            String endpoint)
            throws Exception {
        var capabilities = List.of(
                LlmRegistry.Capability.VIDEO,
                LlmRegistry.Capability.GEMINI_GENERATE,
                LlmRegistry.Capability.REALTIME,
                LlmRegistry.Capability.PASSTHROUGH);
        for (var capability : capabilities) {
            String adapter =
                    switch (capability) {
                        case VIDEO -> "zhipuai";
                        case GEMINI_GENERATE -> "vertex";
                        default -> "openai";
                    };
            String upstreamModel =
                    switch (capability) {
                        case VIDEO -> "cogvideox-3";
                        case GEMINI_GENERATE -> "gemini-2.5-flash";
                        case REALTIME -> "gpt-realtime";
                        case PASSTHROUGH -> "PATCH /documents/rank";
                        default -> throw new AssertionError("Unexpected capability");
                    };
            var provider =
                    new LlmRegistry.Provider(id(), team, capability.wireName(), endpoint, adapter, true, true, 0);
            registry.createProvider(provider, "provider-test-only");
            var model = new LlmRegistry.Model(
                    id(), team, capability.wireName(), provider.id(), upstreamModel, true, 0, capability);
            registry.createModel(model);
            var approved = issue(http, session, payload("dedicated-" + id(), team, "llm.invoke", model.id()));
            var request = request(approved.bearer());
            assertThat(caller.discover(request)).containsExactly(new LlmCallerStore.Alias(model.id(), model.name()));
            var selected = caller.invoke(request, model.name(), (credential, current, protocol, uri, secret) -> {
                assertThat(credential).isEqualTo(approved.id());
                assertThat(protocol).isEqualTo(adapter);
                assertThat(uri.toString()).isEqualTo(endpoint);
                return current;
            });
            assertThat(selected.selectedMemberId()).isNotBlank();
            assertThat(selected)
                    .usingRecursiveComparison()
                    .ignoringFields("selectedMemberId")
                    .isEqualTo(model);
        }
    }

    private static void patch(HttpClient http, java.net.URI uri, String bearer, String payload, int status)
            throws Exception {
        var request = HttpRequest.newBuilder(uri)
                .header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(payload));
        if (bearer != null) request.header("Authorization", "Bearer " + bearer);
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode())
                .as("PATCH response %s", response.body())
                .isEqualTo(status);
        assertThat(response.headers().firstValue("cache-control")).contains("no-store");
        assertThat(response.body()).doesNotContain("access_token");
    }

    private record Issued(String id, String bearer) {
        @Override
        public String toString() {
            return id;
        }
    }

    private static Issued issue(NettyHttp1TestServer netty, String session, String payload) throws Exception {
        var response = netty.post("/tokens", session, payload);
        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(response.headers().firstValue("cache-control")).contains("no-store");
        var data = JSON.readTree(response.body());
        return new Issued(
                data.path("token").path("id").asText(),
                data.path("access_token").asText());
    }

    private static String payload(String name, String team, String permission, String... models) {
        var json = JSON.createObjectNode().put("name", name).put("team_id", team);
        json.putArray("permissions").add(permission);
        var ids = json.putArray("allowed_model_ids");
        for (var m : models) ids.add(m);
        return json.toString();
    }

    private static StoreRegistry stores(HikariDataSource pool, StandardDatabaseDialect dialect) {
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var builder = StoreRegistry.builder();
        new LlmJdbcModule().register(builder, new JdbcStoreContext(pool, dialect, cipher));
        return builder.build();
    }

    private static AuthService auth(HikariDataSource db) {
        return new AuthService(
                CleverConfig.fromSystem(),
                JWT,
                new JdbcApiTokenStore(db),
                new JdbcIdentityStore(db),
                new SessionTokenService(new JdbcSessionTokenStore(db)));
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private static LlmRegistry.Model model(String team, String provider, String alias) {
        return new LlmRegistry.Model(id(), team, alias, provider, "native", true, 0);
    }

    private static GatewayRequest request(String token) {
        return withHeaders(token == null ? Map.of() : Map.of("authorization", List.of("Bearer " + token)));
    }

    private static GatewayRequest withHeaders(Map<String, List<String>> headers) {
        return new GatewayRequest("GET", "/v1/models", null, headers, new byte[0], null);
    }
}
