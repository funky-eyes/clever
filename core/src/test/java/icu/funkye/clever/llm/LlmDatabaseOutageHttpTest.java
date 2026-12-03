package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.*;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.h2.tools.Server;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Real TCP gateway and H2 database shutdown/restart; not a PostgreSQL/MySQL substitute. */
class LlmDatabaseOutageHttpTest {
    @Test
    void warmChatSurvivesDatabaseStopAndFlushesAfterRestart(@TempDir Path directory) throws Exception {
        Server database = Server.createTcpServer("-tcpPort", "0", "-baseDir", directory.toString(), "-ifNotExists")
                .start();
        int port = database.getPort();
        String url = "jdbc:h2:tcp://127.0.0.1:" + port + "/outage;MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var jwt = new LocalJwtService(Optional.of("test-only-h2-tcp-outage-signing-key"));
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new AtomicInteger();
        upstream.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                var body =
                        """
                        {"id":"one","object":"chat.completion","created":1,"model":"upstream",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":2,"completion_tokens":1,"total_tokens":3}}
                        """
                                .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        upstream.start();
        try (var backend = new JdbcStorageBackend(LlmSnapshotCallerTest.config(url), cipher)) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner-" + UUID.randomUUID(), null, null, "hash", false, List.of());
            var team = identities
                    .createTeam("team-" + UUID.randomUUID(), "", owner.id(), List.of())
                    .id();
            var registry = stores.require(LlmRegistry.class);
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "provider",
                            team,
                            "provider",
                            "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1",
                            "openai",
                            true,
                            true,
                            0),
                    "secret");
            registry.createModel(new LlmRegistry.Model("model", team, "chat", "provider", "upstream", true, 0));
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    "caller", owner.id(), "caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            stores.require(LlmCallerStore.class).issue(token, Set.of("model"));
            var durable = (JdbcLlmUsageStore) stores.require(LlmUsageStore.class);
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            try (var snapshot = new BoundedSnapshot<>(
                            loader::load,
                            Duration.ofMillis(100),
                            Duration.ofSeconds(5),
                            JdbcLlmCompositeSnapshotLoader.Snapshot::sameData,
                            Duration.ofSeconds(20));
                    var prices = new LlmPriceSnapshot(durable);
                    var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled());
                    var transport = new ApacheLlmTransport(2, Duration.ofSeconds(3));
                    var adapter = new OpenAiChatAdapter(
                            transport,
                            Duration.ofSeconds(5),
                            65536,
                            65536,
                            PlatformRuntimeMetrics.disabled(),
                            new LlmAsyncUsageStore(durable, queue, prices))) {
                snapshot.start();
                awaitSnapshot(snapshot, null);
                var auth = new AuthService(
                        CleverConfig.fromSystem(),
                        jwt,
                        stores.require(ApiTokenStore.class),
                        identities,
                        new SessionTokenService(stores.require(SessionTokenStore.class)));
                var access = LlmCallerAccess.fromSystemWithSnapshot(
                        auth,
                        stores.require(LlmCallerStore.class),
                        new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                        LlmOidcCallers.disabled(),
                        registry,
                        stores.require(LlmProviderAccountStore.class),
                        snapshot::get,
                        new LlmAsyncUsageStore(durable, queue, prices));
                var router = new Router();
                new OpenAiApi(access, adapter, 65536).register(router);
                try (var gateway = new NettyHttp1TestServer(router)) {
                    String bearer = jwt.issueApiToken(token);
                    String request = "{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}";
                    assertThat(gateway.post("/v1/chat/completions", bearer, request)
                                    .statusCode())
                            .isEqualTo(200);
                    long flushDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (System.nanoTime() < flushDeadline
                            && durable.aggregate(team, token.jti(), "model").attempts() < 1) Thread.sleep(25);
                    assertThat(durable.aggregate(team, token.jti(), "model").attempts())
                            .isOne();
                    database.stop();
                    long failureDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                    while (System.nanoTime() < failureDeadline && snapshot.refreshFailures() == 0) Thread.sleep(25);
                    assertThat(snapshot.refreshFailures()).isPositive();
                    // The normal freshness bound is five seconds; exercise the longer outage window.
                    Thread.sleep(5200);
                    long begin = System.nanoTime();
                    var during = gateway.post("/v1/chat/completions", bearer, request);
                    assertThat(during.statusCode()).as(during.body()).isEqualTo(200);
                    assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin))
                            .isLessThan(5000);
                    assertThat(queue.queued()).isPositive();
                    database = Server.createTcpServer(
                                    "-tcpPort",
                                    Integer.toString(port),
                                    "-baseDir",
                                    directory.toString(),
                                    "-ifNotExists")
                            .start();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
                    while (System.nanoTime() < deadline) {
                        try {
                            if (durable.aggregate(team, token.jti(), "model").attempts() == 2) break;
                        } catch (Exception unavailable) {
                            /* wait for the pool and writer to recover */
                        }
                        Thread.sleep(100);
                    }
                    assertThat(durable.aggregate(team, token.jti(), "model").attempts())
                            .isEqualTo(2);
                    stores.require(ApiTokenStore.class).revoke(token.jti(), owner.id(), false, now + 1);
                    awaitRevoked(snapshot, token.jti(), team);
                    int before = calls.get();
                    assertThat(gateway.post("/v1/chat/completions", bearer, request)
                                    .statusCode())
                            .isEqualTo(401);
                    assertThat(calls).hasValue(before);
                }
            }
        } finally {
            database.stop();
            upstream.stop(0);
        }
    }

    private static JdbcLlmCompositeSnapshotLoader.Snapshot awaitSnapshot(
            BoundedSnapshot<JdbcLlmCompositeSnapshotLoader.Snapshot> source,
            JdbcLlmCompositeSnapshotLoader.Snapshot previous)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        while (System.nanoTime() < deadline) {
            try {
                var current = source.get();
                if (current != previous) return current;
            } catch (BoundedSnapshot.SnapshotUnavailableException ignored) {
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Snapshot did not become available or observe revocation");
    }

    private static void awaitRevoked(
            BoundedSnapshot<JdbcLlmCompositeSnapshotLoader.Snapshot> source, String token, String team)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        while (System.nanoTime() < deadline) {
            try {
                if (source.get().routes().resolve(token, team, "chat").isEmpty()) return;
            } catch (BoundedSnapshot.SnapshotUnavailableException ignored) {
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Snapshot did not observe token revocation");
    }
}
