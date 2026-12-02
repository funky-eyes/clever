package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LlmOidcCallers;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmProviderAccountStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LlmProviderAccountStoreContractTest {
    private static final String PRIMARY = "primary-fixture-key";
    private static final String SECONDARY = "backup-fixture-key";
    private static final String ROTATED = "rotated-fixture-key";
    private static final String BASE = "https://example.com/v1";
    private static final String RETARGETED = "https://example.com/V1";

    @Test
    void h2() throws Exception {
        contract(StandardDatabaseDialect.H2, memoryUrl(), "sa", "");
    }

    @Test
    void postgres() throws Exception {
        external(StandardDatabaseDialect.POSTGRESQL, "POSTGRES");
    }

    @Test
    void mysql() throws Exception {
        external(StandardDatabaseDialect.MYSQL, "MYSQL");
    }

    @Test
    void finalDispatchReadsAccountAndGrantTogether() throws Exception {
        finalDispatchReadsAccountAndGrantTogether(StandardDatabaseDialect.H2, memoryUrl(), "sa", "");
    }

    private static void finalDispatchReadsAccountAndGrantTogether(
            StandardDatabaseDialect dialect, String url, String user, String password) throws Exception {
        var beforeAccountRead = new AtomicReference<LlmCallerStore.Recheck>();
        var verificationSql = new AtomicReference<String>();
        var config = config(url, user, password);
        try (var writer = new HikariDataSource(config);
                var reader = new HikariDataSource(config) {
                    @Override
                    public Connection getConnection() throws SQLException {
                        return observeAccountRead(super.getConnection(), beforeAccountRead, verificationSql);
                    }
                }) {
            new JdbcSchemaMigrator(writer, dialect).migrate();
            var cipher = cipher();
            var registry = new JdbcLlmRegistry(writer, cipher);
            var accountWriter = new JdbcLlmProviderAccountStore(writer, cipher);
            var accountReader = new JdbcLlmProviderAccountStore(reader, cipher);
            var identities = new JdbcIdentityStore(writer);
            identities.ensureBuiltInRoles();
            String suffix = id().substring(0, 12);
            var owner = identities.createUser("fence-owner-" + suffix, null, null, "hash", true, List.of());
            String team = identities
                    .createTeam("fence-team-" + suffix, "", owner.id(), List.of())
                    .id();
            String provider = id(), model = id(), platform = LlmRegistry.PLATFORM;
            String endpoint = "http://127.0.0.1:6011/v1";
            String alias = "fenced-" + suffix;
            registry.createProvider(
                    new LlmRegistry.Provider(provider, platform, alias, endpoint, "openai", true, true, 0), PRIMARY);
            registry.createModel(new LlmRegistry.Model(model, platform, alias, provider, "wire", true, 0));
            registry.grantModel(model, team);
            var granted = registry.models(team, "", 10).getFirst();
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    id(), owner.id(), "fenced", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            registry.issue(token, Set.of(granted.id()));
            var jwt = new LocalJwtService(Optional.of("local-test-only-signing-key-for-account-fence"));
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    new JdbcApiTokenStore(writer),
                    identities,
                    new SessionTokenService(new JdbcSessionTokenStore(writer)));
            var request = new GatewayRequest(
                    "GET",
                    "/v1/models",
                    null,
                    Map.of("authorization", List.of("Bearer " + jwt.issueApiToken(token))),
                    new byte[0],
                    null);
            var readRegistry = new JdbcLlmRegistry(reader, cipher);
            var access = new LlmCallerAccess(
                    auth,
                    readRegistry,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                    LlmOidcCallers.disabled(),
                    readRegistry,
                    accountReader);
            var caller = access.verify(request);
            var route = registry.resolveGranted(token.jti(), team, alias);
            accountWriter.replaceSecondary(provider, 0, 0, true, true, SECONDARY);
            var selected = accountReader.plan(route).choices().getLast();

            var dispatched = new AtomicInteger();
            LlmCallerAccess.Dispatch<String> send = (id, registration, adapter, uri, secret) -> {
                dispatched.incrementAndGet();
                return secret;
            };
            assertThat(access.dispatchAccount(caller, route, selected, send)).isEqualTo(SECONDARY);

            beforeAccountRead.set(
                    () -> accountWriter.replaceSecondary(provider, 0, selected.version(), true, true, ROTATED));
            assertThatThrownBy(() -> access.dispatchAccount(caller, route, selected, send))
                    .isInstanceOf(LlmProviderAccountStore.Unavailable.class);
            var replacement = accountReader.plan(route).choices().getLast();
            assertThat(replacement.id()).isEqualTo(selected.id());

            beforeAccountRead.set(() -> registry.revokeModel(model, team));
            assertThatThrownBy(() -> access.dispatchAccount(caller, route, replacement, send))
                    .isInstanceOf(LlmRegistry.Conflict.class);
            assertThat(verificationSql.get()).contains("clever_llm_token_model", "clever_llm_provider_account");
            assertThat(dispatched.get()).isOne();
        }
    }

    private static Connection observeAccountRead(
            Connection connection,
            AtomicReference<LlmCallerStore.Recheck> beforeAccountRead,
            AtomicReference<String> verificationSql) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())
                            && args[0] instanceof String sql
                            && sql.contains("LEFT JOIN clever_llm_provider_account a")) {
                        var mutation = beforeAccountRead.getAndSet(null);
                        if (mutation != null) {
                            verificationSql.set(sql);
                            mutation.run();
                        }
                    }
                    try {
                        return method.invoke(connection, args);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    private static void external(StandardDatabaseDialect dialect, String database) throws Exception {
        String prefix = "CLEVER_TEST_" + database + "_";
        String url = System.getenv(prefix + "URL");
        assumeTrue(url != null && !url.isBlank());
        String user = System.getenv(prefix + "USER"), password = System.getenv(prefix + "PASSWORD");
        contract(dialect, url, user, password);
        finalDispatchReadsAccountAndGrantTogether(dialect, url, user, password);
    }

    private static void contract(StandardDatabaseDialect dialect, String url, String user, String password)
            throws Exception {
        var config = config(url, user, password);
        try (var db = new HikariDataSource(config);
                var peer = new HikariDataSource(config);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            new JdbcSchemaMigrator(db, dialect).migrate();
            var cipher = cipher();
            var registry = new JdbcLlmRegistry(db, cipher);
            var writer = new JdbcLlmProviderAccountStore(db, cipher);
            var reader = new JdbcLlmProviderAccountStore(peer, cipher);
            String provider = createProvider(registry, LlmRegistry.PLATFORM, "openai");
            var route = route(provider, 0, BASE);
            var ordinary = reader.plan(route);
            assertThat(ordinary.pooled()).isFalse();
            assertThat(ordinary.choices()).containsExactly(new LlmProviderAccountStore.Selection(provider, 0, true, 0));
            assertThat(reader.secret(route, ordinary.choices().getFirst(), PRIMARY))
                    .isEqualTo(PRIMARY);
            assertThat(reader.settings(provider).accounts().getLast().id()).isNull();
            assertThatThrownBy(() -> writer.replaceSecondary(provider, 0, 0, true, false, null))
                    .isInstanceOf(IllegalArgumentException.class);

            var created = writer.replaceSecondary(provider, 0, 0, true, true, SECONDARY);
            assertThat(created.providerVersion()).isZero();
            var chosen = reader.plan(route);
            assertThat(chosen.pooled()).isTrue();
            assertThat(chosen.choices()).hasSize(2);
            var primary = chosen.choices().getFirst();
            var backup = chosen.choices().getLast();
            assertThat(backup.id()).isNotEqualTo(provider);
            assertThat(backup.version()).isOne();
            assertThat(reader.secret(route, backup, PRIMARY)).isEqualTo(SECONDARY);
            try (var connection = db.getConnection();
                    var read = connection.prepareStatement(
                            "SELECT secret_enc FROM clever_llm_provider_account WHERE id=?")) {
                read.setString(1, backup.id());
                try (var row = read.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getString(1)).startsWith("v2:").doesNotContain(SECONDARY);
                }
            }

            var gate = new CountDownLatch(1);
            var first = threads.submit(() -> {
                gate.await();
                writer.limited(route, primary, 65_000, "rate_limited");
                return null;
            });
            var second = threads.submit(() -> {
                gate.await();
                reader.limited(route, primary, 500, "provider-error-body-must-not-persist");
                return null;
            });
            gate.countDown();
            first.get();
            second.get();
            assertThat(reader.plan(route).choices().getFirst().cooldownRemainingMillis())
                    .isGreaterThan(30_000);
            var limited = reader.settings(provider).accounts().getFirst();
            assertThat(limited.rateLimitCount()).isEqualTo(2);
            assertThat(limited.lastReason()).isEqualTo("rate_limited");
            assertThat(limited.lastRateLimitAtMillis()).isNotNull();
            assertThatThrownBy(() -> reader.secret(route, primary, PRIMARY))
                    .isInstanceOf(LlmProviderAccountStore.Unavailable.class);
            assertThat(reader.secret(route, backup, PRIMARY)).isEqualTo(SECONDARY);
            writer.limited(route, backup, 90_000, "quota_exhausted");
            assertThat(reader.settings(provider).accounts().getLast().lastReason())
                    .isEqualTo("quota_exhausted");
            assertThatThrownBy(() -> reader.secret(route, backup, PRIMARY))
                    .isInstanceOf(LlmProviderAccountStore.Unavailable.class);

            exerciseUsage(db, provider, backup.id(), reader);
            assertThatThrownBy(() -> writer.replaceSecondary(provider, 0, 0, true, true, ROTATED))
                    .isInstanceOf(LlmRegistry.Conflict.class);
            var rotated = writer.replaceSecondary(provider, 0, 1, true, true, ROTATED)
                    .accounts()
                    .getLast();
            assertThat(rotated.id()).isEqualTo(backup.id());
            assertThat(rotated.version()).isEqualTo(2);
            writer.limited(route, backup, 65_000, "rate_limited");
            var fresh = reader.plan(route).choices();
            assertThat(fresh.getLast().cooldownRemainingMillis()).isZero();
            assertThat(fresh.getFirst().cooldownRemainingMillis()).isPositive();
            assertThat(reader.secret(route, fresh.getLast(), PRIMARY)).isEqualTo(ROTATED);
            assertThatThrownBy(() -> reader.secret(route, backup, PRIMARY))
                    .isInstanceOf(LlmProviderAccountStore.Unavailable.class);

            var providerData = registry.provider(LlmRegistry.PLATFORM, provider).orElseThrow();
            registry.updateProvider(
                    new LlmRegistry.Provider(
                            provider, LlmRegistry.PLATFORM, providerData.name(), RETARGETED, "openai", true, true, 0),
                    true,
                    PRIMARY);
            var redirected = reader.settings(provider);
            assertThat(redirected.providerVersion()).isOne();
            assertThat(redirected.accounts().getLast().needsRotation()).isTrue();
            assertThat(reader.plan(route(provider, 1, RETARGETED)).pooled()).isFalse();
            assertThatThrownBy(() -> reader.secret(route(provider, 1, RETARGETED), fresh.getLast(), PRIMARY))
                    .isInstanceOf(LlmProviderAccountStore.Unavailable.class);
            assertThatThrownBy(() -> writer.replaceSecondary(provider, 0, 2, false, true, SECONDARY))
                    .isInstanceOf(LlmRegistry.Conflict.class);
            assertThatThrownBy(() -> writer.replaceSecondary(provider, 1, 2, true, false, null))
                    .isInstanceOf(IllegalArgumentException.class);
            var restored = writer.replaceSecondary(provider, 1, 2, true, true, SECONDARY);
            assertThat(restored.accounts().getLast().needsRotation()).isFalse();
            var retained = writer.replaceSecondary(provider, 1, 3, false, false, null)
                    .accounts()
                    .getLast();
            assertThat(retained.hasSecret()).isTrue();
            assertThat(retained.enabled()).isFalse();
            var cleared = writer.replaceSecondary(provider, 1, 4, false, true, null)
                    .accounts()
                    .getLast();
            assertThat(cleared.hasSecret()).isFalse();
            assertThat(cleared.id()).isEqualTo(backup.id());
            registry.deleteProvider(LlmRegistry.PLATFORM, provider, 1);
            try (var c = db.getConnection();
                    var statement = c.prepareStatement(
                            "SELECT COUNT(*) FROM clever_llm_provider_account_limit WHERE provider_id=?")) {
                statement.setString(1, provider);
                try (var rows = statement.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong(1)).isZero();
                }
            }
        }
    }

    private static void exerciseUsage(
            HikariDataSource db, String provider, String backup, JdbcLlmProviderAccountStore reader) throws Exception {
        var accounting = new JdbcLlmUsageStore(db);
        var model = new LlmRegistry.Model(id(), LlmRegistry.PLATFORM, "account-traffic", provider, "model", true, 0);
        var actual = new LlmUsageStore.Key(id(), 1);
        var estimate = new LlmUsageStore.Key(id(), 1);
        var historical = new LlmUsageStore.Key(id(), 1);
        long now = System.currentTimeMillis();
        for (var call : List.of(actual, estimate, historical)) {
            assertThat(accounting.begin(call, "fixture-caller", model, false, now))
                    .isTrue();
            assertThat(accounting.finish(
                            call,
                            LlmStreamOutcome.SUCCESS,
                            new LlmUsageStore.Counts(5, 3, null, 8, null, call.equals(estimate)),
                            12,
                            null))
                    .isTrue();
        }
        try (var c = db.getConnection();
                var statement =
                        c.prepareStatement("UPDATE clever_llm_usage SET account_id=? WHERE request_id IN (?,?)")) {
            statement.setString(1, backup);
            statement.setString(2, actual.requestId());
            statement.setString(3, estimate.requestId());
            assertThat(statement.executeUpdate()).isEqualTo(2);
        }
        var status = reader.settings(provider).accounts();
        assertThat(status.getFirst().attempts24h()).isZero();
        assertThat(status.getLast().attempts24h()).isEqualTo(2);
        assertThat(status.getLast().inputTokens24h()).isEqualByComparingTo("5");
        assertThat(status.getLast().outputTokens24h()).isEqualByComparingTo("3");
    }

    @Test
    void nativeAnthropicMessagesFailOverAndAttributeBothAccounts() throws Exception {
        String success =
                """
                {"id":"msg_1","type":"message","role":"assistant","model":"native-model",
                 "content":[{"type":"text","text":"completed"}],"stop_reason":"end_turn",
                 "usage":{"input_tokens":5,"output_tokens":3}}
                """;
        var received = new CopyOnWriteArrayList<String>();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/messages", exchange -> {
            try (exchange) {
                var key = exchange.getRequestHeaders().getFirst("x-api-key");
                received.add(key);
                var request = OpenAiChatJson.JSON.readTree(exchange.getRequestBody());
                if (!"native-model".equals(request.path("model").textValue())
                        || !AnthropicMessages.VERSION.equals(
                                exchange.getRequestHeaders().getFirst("anthropic-version"))) {
                    exchange.sendResponseHeaders(400, -1);
                } else if (PRIMARY.equals(key)) {
                    exchange.getResponseHeaders().set("Retry-After", "60");
                    exchange.sendResponseHeaders(429, -1);
                } else if (SECONDARY.equals(key)) {
                    var bytes = success.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                } else {
                    exchange.sendResponseHeaders(401, -1);
                }
            }
        });
        upstream.start();
        var pool = config(memoryUrl(), "sa", "");
        var timeout = Duration.ofSeconds(5);
        try (var db = new HikariDataSource(pool);
                var peer = new HikariDataSource(pool);
                var transport = new ApacheLlmTransport(1, timeout);
                var adapter = new OpenAiChatAdapter(
                        transport,
                        timeout,
                        4096,
                        4096,
                        PlatformRuntimeMetrics.disabled(),
                        new JdbcLlmUsageStore(peer))) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var cipher = cipher();
            var registry = new JdbcLlmRegistry(db, cipher);
            var accounts = new JdbcLlmProviderAccountStore(db, cipher);
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("native-owner", null, null, "hash", false, List.of());
            String team = identities
                    .createTeam("native-team", "", owner.id(), List.of())
                    .id();
            String provider = id(), model = id();
            String endpoint = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1";
            registry.createProvider(
                    new LlmRegistry.Provider(
                            provider, LlmRegistry.PLATFORM, "native", endpoint, "anthropic", true, true, 0),
                    PRIMARY);
            registry.createModel(new LlmRegistry.Model(
                    model, LlmRegistry.PLATFORM, "native-alias", provider, "native-model", true, 0));
            registry.grantModel(model, team);
            var granted = registry.models(team, "", 10).getFirst();
            String secondary = accounts.replaceSecondary(provider, 0, 0, true, true, SECONDARY)
                    .accounts()
                    .getLast()
                    .id();
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    id(), owner.id(), "native", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            registry.issue(token, Set.of(granted.id()));
            var jwt = new LocalJwtService(Optional.of("test-only-anthropic-account-signing-key"));
            String bearer = jwt.issueApiToken(token);

            var routers = new ArrayList<Router>();
            for (var source : List.of(db, peer)) {
                var reader = new JdbcLlmRegistry(source, cipher);
                var auth = new AuthService(
                        CleverConfig.fromSystem(),
                        jwt,
                        new JdbcApiTokenStore(source),
                        new JdbcIdentityStore(source),
                        new SessionTokenService(new JdbcSessionTokenStore(source)));
                var access = new LlmCallerAccess(
                        auth,
                        reader,
                        new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                        LlmOidcCallers.disabled(),
                        reader,
                        new JdbcLlmProviderAccountStore(source, cipher));
                var router = new Router();
                new OpenAiApi(access, adapter, 4096).register(router);
                routers.add(router);
            }

            var first = nativeMessage(routers.getFirst(), bearer);
            assertThat(received).containsExactly(PRIMARY, SECONDARY);
            var peerView = new JdbcLlmProviderAccountStore(peer, cipher)
                    .settings(provider)
                    .accounts();
            var primary = peerView.getFirst();
            assertThat(primary.lastReason()).isEqualTo("rate_limited");
            assertThat(primary.cooldownUntilMillis()).isGreaterThan(primary.lastRateLimitAtMillis());
            assertThat(peerView.getLast().outputTokens24h()).isEqualByComparingTo("3");

            var second = nativeMessage(routers.getLast(), bearer);
            assertThat(received).containsExactly(PRIMARY, SECONDARY, SECONDARY);
            var usage = new JdbcLlmUsageStore(peer);
            assertThat(usage.diagnostics(team, first.headers().get("x-clever-request-id")))
                    .extracting(LlmUsageStore.Attempt::accountId)
                    .containsExactly(provider, secondary);
            assertThat(usage.diagnostics(team, second.headers().get("x-clever-request-id")))
                    .extracting(LlmUsageStore.Attempt::accountId)
                    .containsExactly(secondary);
        } finally {
            upstream.stop(0);
        }
    }

    private static GatewayResponse nativeMessage(Router router, String bearer) throws Exception {
        String path = "/v1/messages";
        var request = new GatewayRequest(
                "POST",
                path,
                null,
                Map.of(
                        "authorization", List.of("Bearer " + bearer),
                        "content-type", List.of("application/json"),
                        "anthropic-version", List.of(AnthropicMessages.VERSION)),
                """
                {"model":"native-alias","max_tokens":12,"messages":[{"role":"user","content":"question"}]}
                """
                        .getBytes(StandardCharsets.UTF_8),
                new InetSocketAddress("127.0.0.1", 1234));
        var response = router.lookup("POST", path).handler().handle(request);
        var body = OpenAiChatJson.JSON.readTree(response.body());
        assertThat(response.status()).as(body.toString()).isEqualTo(200);
        assertThat(body.path("model").textValue()).isEqualTo("native-alias");
        assertThat(body.path("content").path(0).path("text").textValue()).isEqualTo("completed");
        return response;
    }

    @Test
    void accountManagementRequiresGlobalPermissionAndKeepsSecretsWriteOnly() throws Exception {
        try (var db = new HikariDataSource(config(memoryUrl(), "sa", ""))) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var cipher = cipher();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var admin = identities.createUser("platform", null, null, "hash", true, List.of());
            var member = identities.createUser("team-admin", null, null, "hash", false, List.of());
            String team =
                    identities.createTeam("team", "", member.id(), List.of()).id();
            var registry = new JdbcLlmRegistry(db, cipher);
            var accounts = new JdbcLlmProviderAccountStore(db, cipher);
            String providerId = createProvider(registry, LlmRegistry.PLATFORM, "anthropic");
            String teamProvider = createProvider(registry, team, "openai");
            String providerPath = "/llm/providers/" + providerId + "/accounts";
            String configPath = providerPath + "/secondary";
            var tokens = new JdbcApiTokenStore(db);
            var jwt = new LocalJwtService(Optional.of("test-only-llm-accounts-signing-key-for-tests"));
            var sessionTokens = new SessionTokenService(new JdbcSessionTokenStore(db));
            var auth = new AuthService(CleverConfig.fromSystem(), jwt, tokens, identities, sessionTokens);
            var auditStore = new JdbcAuditTrailStore(db);
            var audit = new AuditTrailService(auditStore, identities);
            var router = new Router();
            var management = new LlmManagementApi(auth, registry, new UpstreamTargetPolicy(Set.of(), false), audit);
            var usage = new JdbcLlmUsageStore(db);
            management.register(router, usage);
            management.registerProviderAccounts(router, accounts);
            long now = Instant.now().getEpochSecond();
            String administrator = sessionTokens
                    .issue(jwt, admin.id(), null, admin.version(), now, now + 3600)
                    .token();
            String narrowed = sessionTokens
                    .issue(jwt, admin.id(), Set.of(team), admin.version(), now, now + 3600)
                    .token();
            String teamAdministrator = sessionTokens
                    .issue(jwt, member.id(), null, member.version(), now, now + 3600)
                    .token();
            String create = "{\"version\":0,\"provider_version\":0,\"enabled\":true,\"secret\":\"" + SECONDARY + "\"}";
            call(router, "GET", providerPath, null, "", 401);
            call(router, "GET", providerPath, teamAdministrator, "", 403);
            call(router, "GET", providerPath, narrowed, "", 403);
            call(router, "PUT", configPath, teamAdministrator, create, 403);
            call(router, "GET", "/llm/providers/" + teamProvider + "/accounts", administrator, "", 404);
            call(router, "PUT", configPath, administrator, create.replace("true", "null"), 400);
            call(router, "PUT", configPath, administrator, create.replace(SECONDARY, "bad\\r\\nvalue"), 400);
            var before =
                    call(router, "GET", providerPath, administrator, "", 200).path("accounts");
            assertThat(before.path(1).path("version").intValue()).isZero();
            assertThat(before.path(1).path("id").isNull()).isTrue();
            var created = call(router, "PUT", configPath, administrator, create, 200);
            assertThat(created.path("accounts").path(1).path("version").intValue())
                    .isOne();
            assertThat(created.path("accounts").path(1).path("has_secret").booleanValue())
                    .isTrue();
            assertThat(created.toString()).doesNotContain(PRIMARY, SECONDARY);
            call(router, "PUT", configPath, administrator, create, 409);
            assertThat(call(router, "GET", providerPath, administrator, "", 200).toString())
                    .doesNotContain(PRIMARY, SECONDARY);

            String primaryPath = providerPath + "/primary";
            String primaryTags =
                    """
                    {"provider_version":0,"tags":{"region":"CN"}}
                    """;
            call(router, "PUT", primaryPath, teamAdministrator, primaryTags, 403);
            call(router, "PUT", primaryPath, administrator, primaryTags.replace("\"CN\"", "42"), 400);
            var tagged = call(router, "PUT", primaryPath, administrator, primaryTags, 200);
            assertThat(tagged.path("provider_version").longValue()).isOne();
            assertThat(tagged.path("accounts")
                            .path(0)
                            .path("tags")
                            .path("region")
                            .asText())
                    .isEqualTo("CN");
            call(router, "PUT", primaryPath, administrator, primaryTags, 409);
            var backupTags = call(
                    router,
                    "PUT",
                    configPath,
                    administrator,
                    """
                    {"version":1,"provider_version":1,"enabled":true,"tags":{"region":"cn"}}
                    """,
                    200);
            assertThat(backupTags
                            .path("accounts")
                            .path(1)
                            .path("tags")
                            .path("region")
                            .asText())
                    .isEqualTo("cn");
            assertThat(backupTags.path("accounts").path(1).path("has_secret").booleanValue())
                    .isTrue();
            assertThat(backupTags.toString()).doesNotContain(PRIMARY, SECONDARY);

            String budgetsPath = "/teams/" + team + "/llm/conditional-budgets";
            String conditional =
                    """
                    {"match":{"member_id":"%s","provider_account_tag:region":"cn"},
                     "currency":"USD","limit":"10","period":"month","timezone":"UTC"}
                    """;
            call(router, "POST", budgetsPath, teamAdministrator, conditional.formatted(admin.id()), 404);
            var budget = call(router, "POST", budgetsPath, teamAdministrator, conditional.formatted(member.id()), 201);
            assertThat(budget.path("match").path("member_id").asText()).isEqualTo(member.id());
            assertThat(budget.path("match").path("provider_account_tag:region").asText())
                    .isEqualTo("cn");

            String accountId = created.path("accounts").path(1).path("id").asText();
            String platformLookup =
                    "?request_id=" + recordedAttempt(db, usage, LlmRegistry.PLATFORM, providerId, accountId);
            String teamLookup = "?request_id=" + recordedAttempt(db, usage, team, providerId, accountId);
            var platformAttempts = call(router, "GET", "/llm/usage/attempts" + platformLookup, administrator, "", 200)
                    .path("attempts");
            assertThat(platformAttempts.path(0).path("account_id").asText()).isEqualTo(accountId);
            var explanation = call(router, "GET", "/llm/usage/explain" + platformLookup, administrator, "", 200)
                    .path("explanation")
                    .path("attempts")
                    .path(0);
            assertThat(explanation.path("account_id").asText()).isEqualTo(accountId);
            String teamUsage = "/teams/" + team + "/llm/usage/";
            var teamAttempt = call(router, "GET", teamUsage + "attempts" + teamLookup, teamAdministrator, "", 200)
                    .path("attempts")
                    .path(0);
            assertThat(teamAttempt.path("provider_id").asText()).isEqualTo(providerId);
            assertThat(teamAttempt.has("account_id")).isFalse();
            var teamExplanation = call(router, "GET", teamUsage + "explain" + teamLookup, teamAdministrator, "", 200)
                    .path("explanation")
                    .path("attempts")
                    .path(0);
            assertThat(teamExplanation.path("provider_id").asText()).isEqualTo(providerId);
            assertThat(teamExplanation.has("account_id")).isFalse();
        }
    }

    private static String recordedAttempt(
            HikariDataSource db, LlmUsageStore usage, String scope, String provider, String accountId)
            throws Exception {
        var key = new LlmUsageStore.Key(id(), 1);
        var model = new LlmRegistry.Model(id(), scope, "diagnostics", provider, "model", true, 0);
        assertThat(usage.begin(key, "test-caller", model, false, System.currentTimeMillis()))
                .isTrue();
        try (var c = db.getConnection();
                var statement = c.prepareStatement("UPDATE clever_llm_usage SET account_id=? WHERE request_id=?")) {
            statement.setString(1, accountId);
            statement.setString(2, key.requestId());
            assertThat(statement.executeUpdate()).isOne();
        }
        return key.requestId();
    }

    private static JsonNode call(Router router, String method, String path, String bearer, String payload, int status)
            throws Exception {
        Map<String, List<String>> headers = bearer == null
                ? Map.of()
                : Map.of("authorization", List.of("Bearer " + bearer), "content-type", List.of("application/json"));
        int queryStart = path.indexOf('?');
        String routePath = queryStart < 0 ? path : path.substring(0, queryStart);
        String query = queryStart < 0 ? null : path.substring(queryStart + 1);
        var route = router.lookup(method, routePath);
        var request = new GatewayRequest(
                method,
                routePath,
                query,
                headers,
                payload.getBytes(StandardCharsets.UTF_8),
                new InetSocketAddress("127.0.0.1", 1234),
                route.pathParams());
        var response = route.handler().handle(request);
        assertThat(response.status())
                .as(new String(response.body(), StandardCharsets.UTF_8))
                .isEqualTo(status);
        assertThat(response.headers()).containsEntry("cache-control", "no-store");
        return OpenAiChatJson.JSON.readTree(response.body());
    }

    private static String createProvider(JdbcLlmRegistry registry, String scope, String adapter) throws Exception {
        String provider = id();
        registry.createProvider(
                new LlmRegistry.Provider(provider, scope, provider, BASE, adapter, true, true, 0), PRIMARY);
        return provider;
    }

    private static LlmRegistry.Route route(String provider, long version, String endpoint) {
        return new LlmRegistry.Route(
                LlmRegistry.PLATFORM, "alias", "model-id", 0, provider, version, endpoint, 0, "openai");
    }

    private static SecretCipher cipher() {
        return SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
    }

    private static HikariConfig config(String url, String user, String password) {
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(3);
        return config;
    }

    private static String memoryUrl() {
        return "jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
