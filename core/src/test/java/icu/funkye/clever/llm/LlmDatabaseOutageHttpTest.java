package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.*;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.plugins.*;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.h2.tools.Server;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Real TCP gateway and H2 database shutdown/restart; not a PostgreSQL/MySQL substitute. */
class LlmDatabaseOutageHttpTest {
    @Test
    void httpHooksUseLlmPolicySnapshotDuringOutageAndFenceChanges(@TempDir Path directory) throws Exception {
        try (var database = new FileDatabaseProcess(directory)) {
            database.start();
            String url =
                    "jdbc:h2:tcp://127.0.0.1:" + database.port + "/plugin-outage;MODE=MySQL;DATABASE_TO_LOWER=TRUE";
            verifyPluginOutage(
                    LlmSnapshotCallerTest.config(url), () -> database.checkpoint(url), database::stop, database::start);
        }
    }

    @FunctionalInterface
    interface OutageAction {
        void run() throws Exception;
    }

    static void verifyPluginOutage(
            CleverConfig config, OutageAction checkpoint, OutageAction stop, OutageAction restart) throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 18);
        String providerId = "plugin-provider-" + suffix;
        String modelId = "plugin-model-" + suffix;
        var databaseStopped = new AtomicBoolean();
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var jwt = new LocalJwtService(Optional.of("test-only-llm-plugin-snapshot-signing-key"));
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var upstreamCalls = new AtomicInteger();
        var hold = new AtomicBoolean();
        var arrived = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        upstream.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                int number = upstreamCalls.incrementAndGet();
                if (hold.get()) {
                    arrived.countDown();
                    try {
                        if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("Held upstream timed out");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException(interrupted);
                    }
                }
                byte[] body =
                        "{\"id\":\"one\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"upstream\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"answer-%d\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":2,\"completion_tokens\":1,\"total_tokens\":3}}"
                                .formatted(number)
                                .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        upstream.start();
        try (var backend = new JdbcStorageBackend(config, cipher)) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner =
                    identities.createUser("plugin-owner-" + UUID.randomUUID(), null, null, "hash", false, List.of());
            var team = identities
                    .createTeam("plugin-team-" + UUID.randomUUID(), "", owner.id(), List.of())
                    .id();
            var registry = stores.require(LlmRegistry.class);
            registry.createProvider(
                    new LlmRegistry.Provider(
                            providerId,
                            team,
                            "provider",
                            "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1",
                            "openai",
                            true,
                            true,
                            0),
                    "secret");
            registry.createModel(new LlmRegistry.Model(modelId, team, "chat", providerId, "upstream", true, 0));
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    "plugin-caller-" + suffix,
                    "bootstrap",
                    "caller-" + suffix,
                    Set.of("llm.invoke"),
                    Set.of(team),
                    true,
                    now,
                    now + 3600,
                    null);
            stores.require(LlmCallerStore.class).issue(token, Set.of(modelId));
            var runtime = stores.require(PluginRuntimeStore.class);
            try (var restoreGlobal = LlmCooldownHttpSnapshotTest.GlobalPluginFixture.capture(config)) {
                runtime.setGloballyEnabled(false, "test");
                var borrowedOnRequest = new AtomicInteger();
                var trackedRuntime = (PluginRuntimeStore) java.lang.reflect.Proxy.newProxyInstance(
                        PluginRuntimeStore.class.getClassLoader(),
                        new Class<?>[] {PluginRuntimeStore.class},
                        (proxy, method, args) -> {
                            if (method.getName().equals("snapshot")) borrowedOnRequest.incrementAndGet();
                            try {
                                return method.invoke(runtime, args);
                            } catch (java.lang.reflect.InvocationTargetException error) {
                                throw error.getCause();
                            }
                        });
                var pre = new AtomicInteger();
                var post = new AtomicInteger();
                var mutate = new AtomicBoolean();
                var selected = new java.util.concurrent.atomic.AtomicReference<
                        BoundedSnapshot<JdbcLlmCompositeSnapshotLoader.Snapshot>>();
                var plugin = new CleverPlugin() {
                    public String name() {
                        return "llm-http-snapshot-test-" + suffix;
                    }

                    public Set<PluginHook> hooks() {
                        return Set.of(PluginHook.HTTP_PRE_REQUEST, PluginHook.HTTP_POST_REQUEST);
                    }

                    public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
                        pre.incrementAndGet();
                        if (mutate.get()) {
                            var current = selected.get().get();
                            try {
                                runtime.setGloballyEnabled(false, "test");
                                awaitSnapshot(selected.get(), current);
                            } catch (Exception failure) {
                                throw new IllegalStateException(failure);
                            }
                        }
                        var headers = context.headers();
                        headers.put("X-Goog-API-Key", "forged-by-plugin");
                        return PluginDecision.allow(headers);
                    }

                    public PluginDecision onHttpPostRequest(HttpPostRequestContext context) {
                        post.incrementAndGet();
                        return PluginDecision.allow(context.responseHeaders());
                    }
                };
                var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
                var durable = (JdbcLlmUsageStore) stores.require(LlmUsageStore.class);
                try (var snapshot = new BoundedSnapshot<>(
                                loader::load,
                                Duration.ofMillis(100),
                                Duration.ofSeconds(5),
                                JdbcLlmCompositeSnapshotLoader.Snapshot::sameData,
                                Duration.ofSeconds(40),
                                JdbcLlmCompositeSnapshotLoader.Snapshot::preparePublication);
                        var pipeline = new PluginPipeline(
                                new PluginRegistry(true, List.of(plugin), trackedRuntime),
                                new PluginExecutionSettings(Duration.ofSeconds(2), Duration.ofSeconds(4), 4));
                        var prices = new LlmPriceSnapshot(durable);
                        var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled());
                        var async = new LlmAsyncUsageStore(durable, queue, prices);
                        var transport = new ApacheLlmTransport(2, Duration.ofSeconds(3));
                        var adapter = new OpenAiChatAdapter(
                                transport,
                                Duration.ofSeconds(5),
                                65536,
                                65536,
                                PlatformRuntimeMetrics.disabled(),
                                async)) {
                    selected.set(snapshot);
                    snapshot.start();
                    awaitSnapshot(snapshot, null);
                    var auth = new AuthService(
                            LlmDataPlaneJdbcIsolationTest.bootstrapConfig(),
                            jwt,
                            stores.require(ApiTokenStore.class),
                            identities,
                            new SessionTokenService(stores.require(SessionTokenStore.class)));
                    var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
                    var callers = LlmCallerAccess.fromSystemWithSnapshot(
                            auth,
                            stores.require(LlmCallerStore.class),
                            targets,
                            LlmOidcCallers.disabled(),
                            registry,
                            stores.require(LlmProviderAccountStore.class),
                            snapshot::get,
                            async);
                    var router = new Router(PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled(), pipeline);
                    LlmHttpPluginSnapshot.configure(router, pipeline, snapshot::get);
                    // H2 has no production shared cache. Require the real store on both matrix engines.
                    var shared = "h2".equals(config.databaseDialect())
                            ? null
                            : (LlmJdbcChatCache) stores.require(LlmSharedChatCache.class);
                    new OpenAiApi(
                                    callers,
                                    adapter,
                                    65536,
                                    65536,
                                    cipher,
                                    TelemetryTracer.disabled(),
                                    new LlmChatGuardrails(),
                                    shared)
                            .register(router);
                    try (var gateway = new NettyHttp1TestServer(router)) {
                        String bearer = jwt.issueApiToken(token);
                        String chat = "{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}";
                        var gateEntered = new java.util.concurrent.CountDownLatch(4);
                        var releaseGate = new java.util.concurrent.CountDownLatch(1);
                        for (int worker = 0; worker < 4; worker++) {
                            assertThat(queue.submitLocal("test-queue-gate-" + worker, () -> {
                                        gateEntered.countDown();
                                        try {
                                            if (!releaseGate.await(30, TimeUnit.SECONDS))
                                                throw new java.sql.SQLException("test queue gate timed out");
                                        } catch (InterruptedException interrupted) {
                                            Thread.currentThread().interrupt();
                                            throw new java.sql.SQLException("test queue gate interrupted", interrupted);
                                        }
                                    }))
                                    .isTrue();
                        }
                        var warmIds = new java.util.HashSet<String>();
                        try {
                            assertThat(gateEntered.await(5, TimeUnit.SECONDS)).isTrue();
                            try (var pool = java.util.concurrent.Executors.newFixedThreadPool(12)) {
                                var requests = new java.util.ArrayList<
                                        java.util.concurrent.Future<java.net.http.HttpResponse<String>>>();
                                for (int i = 0; i < 12; i++)
                                    requests.add(pool.submit(() -> gateway.post("/v1/chat/completions", bearer, chat)));
                                for (var request : requests) {
                                    var response = request.get(10, TimeUnit.SECONDS);
                                    assertThat(response.statusCode()).isEqualTo(200);
                                    warmIds.add(response.headers()
                                            .firstValue("x-clever-request-id")
                                            .orElseThrow());
                                }
                            }
                            assertThat(warmIds).hasSize(12);
                            assertThat(upstreamCalls).hasValue(12);
                            assertThat(queue.queued()).isGreaterThanOrEqualTo(16);
                            for (String id : warmIds)
                                assertThat(durable.diagnostics(team, id)).isEmpty();
                            // A database checkpoint alone cannot include an asynchronously queued record.
                            checkpoint.run();
                            for (String id : warmIds)
                                assertThat(durable.diagnostics(team, id)).isEmpty();
                            releaseGate.countDown();
                            for (String id : warmIds) assertSettled(durable, team, id);
                        } finally {
                            releaseGate.countDown();
                        }
                        assertThat(pre).hasValue(0);
                        assertThat(post).hasValue(0);
                        assertThat(borrowedOnRequest).hasValue(0);
                        checkpoint.run();
                        stop.run();
                        databaseStopped.set(true);
                        long failureDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                        while (snapshot.refreshFailures() == 0 && System.nanoTime() < failureDeadline) Thread.sleep(25);
                        assertThat(snapshot.refreshFailures()).isPositive();
                        assertThat(gateway.get("/v1/models", bearer).statusCode())
                                .isEqualTo(200);
                        var duringOutage = gateway.post("/v1/chat/completions", bearer, chat);
                        assertThat(duringOutage.statusCode()).isEqualTo(200);
                        String outageId = duringOutage
                                .headers()
                                .firstValue("x-clever-request-id")
                                .orElseThrow();
                        assertThat(queue.queued()).isPositive();
                        for (String path : List.of("/v1/embeddings", "/v1/audio/speech", "/v1/images/generations")) {
                            assertThat(gateway.post(path, bearer, "{}").statusCode())
                                    .isNotEqualTo(503);
                        }
                        assertThat(gateway.get("/v1/request-explanations?request_id=" + UUID.randomUUID(), bearer)
                                        .statusCode())
                                .isNotEqualTo(503);
                        assertThat(pre).hasValue(0);
                        assertThat(post).hasValue(0);
                        assertThat(borrowedOnRequest).hasValue(0);
                        restart.run();
                        databaseStopped.set(false);
                        // Reopening the proxy does not replace every broken pooled connection.
                        // Wait for replay before mutating plugin state exactly once.
                        assertSettled(durable, team, outageId, true);
                        runtime.setGloballyEnabled(true, "test");
                        long ready = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                        while (System.nanoTime() < ready
                                && !Boolean.TRUE.equals(
                                        snapshot.get().pluginRuntime().globallyEnabled())) Thread.sleep(25);
                        assertThat(snapshot.get().pluginRuntime().globallyEnabled())
                                .isTrue();
                        var recovered = gateway.post("/v1/chat/completions", bearer, chat);
                        assertThat(recovered.statusCode()).isEqualTo(200);
                        String recoveredId = recovered
                                .headers()
                                .firstValue("x-clever-request-id")
                                .orElseThrow();
                        assertThat(pre).hasValue(1);
                        assertThat(post).hasValue(1);
                        var geminiBody = "{\"contents\":[{\"role\":\"user\",\"parts\":[{\"text\":\"hello\"}]}]}";
                        var gemini = gateway.post(
                                "/v1beta/models/chat:generateContent",
                                null,
                                geminiBody,
                                Map.of("X-Goog-API-Key", List.of(bearer)));
                        // The key authenticated, then the chat-only model rejects the Gemini capability.
                        assertThat(gemini.statusCode()).as(gemini.body()).isEqualTo(403);
                        int sentAfterGemini = upstreamCalls.get();
                        assertThat(gateway.post(
                                                "/v1beta/models/chat:generateContent",
                                                null,
                                                geminiBody,
                                                Map.of("X-Goog-API-Key", List.of(bearer, bearer)))
                                        .statusCode())
                                .isEqualTo(401);
                        assertThat(gateway.post("/v1beta/models/chat:generateContent", null, geminiBody)
                                        .statusCode())
                                .isEqualTo(401);
                        assertThat(upstreamCalls).hasValue(sentAfterGemini);
                        assertThat(pre).hasValue(4);
                        assertThat(post).hasValue(4);
                        assertThat(gateway.post("/v1/chat/completions", bearer, chat, Map.of("Origin", List.of("null")))
                                        .statusCode())
                                .isEqualTo(403);
                        assertThat(pre).hasValue(4);
                        assertThat(post).hasValue(5);
                        int sent = upstreamCalls.get();
                        mutate.set(true);
                        assertThat(gateway.post("/v1/chat/completions", bearer, chat)
                                        .statusCode())
                                .isEqualTo(503);
                        assertThat(upstreamCalls).hasValue(sent);
                        assertThat(borrowedOnRequest).hasValue(0);
                        mutate.set(false);
                        runtime.setGloballyEnabled(true, "test");
                        long enabledDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                        while (System.nanoTime() < enabledDeadline
                                && !Boolean.TRUE.equals(
                                        snapshot.get().pluginRuntime().globallyEnabled())) Thread.sleep(25);
                        assertThat(snapshot.get().pluginRuntime().globallyEnabled())
                                .isTrue();
                        hold.set(true);
                        var inflight = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                            try {
                                return gateway.post("/v1/chat/completions", bearer, chat);
                            } catch (Exception failure) {
                                throw new java.util.concurrent.CompletionException(failure);
                            }
                        });
                        assertThat(arrived.await(5, TimeUnit.SECONDS)).isTrue();
                        var heldKeys = inFlightKeys(async);
                        assertThat(heldKeys).hasSize(1);
                        var heldKey = heldKeys.iterator().next();
                        assertThat(heldKey.attempt()).isEqualTo(1);
                        runtime.setGloballyEnabled(false, "test");
                        long disabledDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                        while (System.nanoTime() < disabledDeadline
                                && !Boolean.FALSE.equals(
                                        snapshot.get().pluginRuntime().globallyEnabled())) Thread.sleep(25);
                        assertThat(snapshot.get().pluginRuntime().globallyEnabled())
                                .isFalse();
                        release.countDown();
                        var unknown = inflight.get(10, TimeUnit.SECONDS);
                        assertThat(unknown.statusCode()).isEqualTo(409);
                        assertThat(unknown.body()).contains("\"outcome\":\"unknown\"", "\"retryable\":false");
                        assertThat(unknown.headers().firstValue("x-should-retry"))
                                .contains("false");
                        assertThat(unknown.headers().firstValue("cache-control"))
                                .contains("no-store");
                        assertThat(upstreamCalls).hasValue(sent + 1);
                        String heldId = heldKey.requestId();
                        assertThat(warmIds).doesNotContain(outageId, recoveredId, heldId);
                        assertThat(Set.of(outageId, recoveredId, heldId)).hasSize(3);
                        assertThat(inFlightKeys(async)).doesNotContain(heldKey);
                        for (String id : warmIds) assertSettled(durable, team, id);
                        for (String id : List.of(outageId, recoveredId, heldId)) assertSettled(durable, team, id);
                        long settledDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                        while (System.nanoTime() < settledDeadline
                                && durable.aggregate(team, token.jti(), modelId).attempts() < sent + 1)
                            Thread.sleep(25);
                        assertThat(durable.aggregate(team, token.jti(), modelId).attempts())
                                .isEqualTo(sent + 1);

                        if (shared != null) {
                            hold.set(false);
                            var previous = snapshot.get();
                            registry.replaceChatPolicy(team, modelId, new LlmRegistry.ChatPolicy(0, null, 300));
                            var published = awaitSnapshot(snapshot, previous);
                            assertThat(published
                                            .routes()
                                            .policy(token.jti(), team, "chat")
                                            .cacheTtlSeconds())
                                    .isEqualTo(300);
                            verifySharedCacheRecovery(
                                    gateway, bearer, chat, upstreamCalls, snapshot, stop, restart, durable, team);

                            assertThat(stores.require(ApiTokenStore.class)
                                            .revoke(
                                                    token.jti(),
                                                    "bootstrap",
                                                    false,
                                                    Instant.now().getEpochSecond()))
                                    .isTrue();
                            awaitRevoked(snapshot, token.jti(), team, "chat");
                            int dispatched = upstreamCalls.get();
                            var denied = gateway.post("/v1/chat/completions", bearer, chat);
                            assertThat(denied.statusCode()).isEqualTo(401);
                            assertThat(denied.body()).doesNotContain("answer-");
                            assertThat(upstreamCalls).hasValue(dispatched);
                        }
                    }
                } finally {
                    if (databaseStopped.get()) restart.run();
                }
            }
        } finally {
            release.countDown();
            upstream.stop(0);
        }
    }

    private static void verifySharedCacheRecovery(
            NettyHttp1TestServer gateway,
            String bearer,
            String chat,
            AtomicInteger upstreamCalls,
            BoundedSnapshot<JdbcLlmCompositeSnapshotLoader.Snapshot> snapshot,
            OutageAction stop,
            OutageAction restart,
            JdbcLlmUsageStore durable,
            String team)
            throws Exception {
        String path = "/v1/chat/completions";
        int before = upstreamCalls.get();
        var warm = gateway.post(path, bearer, chat);
        assertThat(warm.statusCode()).as(warm.body()).isEqualTo(200);
        assertThat(warm.headers().firstValue("x-clever-cache")).contains("miss");
        assertThat(warm.body()).contains("answer-" + (before + 1));
        String warmId = warm.headers().firstValue("x-clever-request-id").orElseThrow();
        assertSettled(durable, team, warmId);
        var hit = gateway.post(path, bearer, chat);
        assertThat(hit.statusCode()).isEqualTo(200);
        assertThat(hit.headers().firstValue("x-clever-cache")).contains("hit");
        assertThat(hit.body()).contains("answer-" + (before + 1));
        assertThat(upstreamCalls).hasValue(before + 1);

        // Cut all JDBC connections. A warm authorization snapshot permits one fresh inference,
        // but neither the old cached response nor a successful shared write may be reported.
        long failures = snapshot.refreshFailures();
        String outageId;
        stop.run();
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (snapshot.refreshFailures() == failures && System.nanoTime() < deadline) Thread.sleep(25);
            assertThat(snapshot.refreshFailures()).isGreaterThan(failures);
            var fresh = gateway.post(path, bearer, chat);
            assertThat(fresh.statusCode()).as(fresh.body()).isEqualTo(200);
            assertThat(fresh.headers().firstValue("x-clever-cache")).isEmpty();
            assertThat(fresh.body()).contains("answer-" + (before + 2));
            outageId = fresh.headers().firstValue("x-clever-request-id").orElseThrow();
            assertThat(outageId).isNotEqualTo(warmId);
            assertThat(upstreamCalls).hasValue(before + 2);
        } finally {
            restart.run();
        }

        assertSettled(durable, team, outageId, true);
        var recovered = gateway.post(path, bearer, chat);
        assertThat(recovered.statusCode()).as(recovered.body()).isEqualTo(200);
        assertThat(recovered.headers().firstValue("x-clever-cache")).contains("hit");
        assertThat(recovered.body()).contains("answer-" + (before + 1));
        assertThat(upstreamCalls).hasValue(before + 2);
    }

    @SuppressWarnings("unchecked")
    private static Set<LlmUsageStore.Key> inFlightKeys(LlmAsyncUsageStore store) throws Exception {
        var field = LlmAsyncUsageStore.class.getDeclaredField("started");
        field.setAccessible(true);
        return Set.copyOf(((Map<LlmUsageStore.Key, ?>) field.get(store)).keySet());
    }

    private static void assertSettled(JdbcLlmUsageStore durable, String team, String requestId) throws Exception {
        assertSettled(durable, team, requestId, false);
    }

    private static void assertSettled(JdbcLlmUsageStore durable, String team, String requestId, boolean recovering)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        Callable<List<LlmUsageStore.Attempt>> read = () -> durable.diagnostics(team, requestId);
        var attempts = readAttempts(read, recovering, deadline);
        while (System.nanoTime() < deadline
                && (attempts.size() != 1
                        || !"SUCCESS".equals(attempts.getFirst().outcome()))) {
            Thread.sleep(25);
            attempts = readAttempts(read, recovering, deadline);
        }
        assertThat(attempts).as("durable usage for %s", requestId).hasSize(1);
        assertThat(attempts.getFirst().ordinal()).isEqualTo(1);
        assertThat(attempts.getFirst().outcome()).isEqualTo("SUCCESS");
        assertThat(attempts.getFirst().usageState()).isEqualTo("provider_reported");
        assertThat(attempts.getFirst().totalTokens()).isEqualTo(3L);
    }

    private static List<LlmUsageStore.Attempt> readAttempts(
            Callable<List<LlmUsageStore.Attempt>> read, boolean recovering, long deadline) throws Exception {
        while (true) {
            try {
                return read.call();
            } catch (SQLException failure) {
                String state = failure.getSQLState();
                // A stale H2 TCP session reports 90067 instead of SQLState class 08.
                boolean disconnected = state != null && (state.startsWith("08") || "90067".equals(state));
                if (!recovering || !disconnected || System.nanoTime() >= deadline) throw failure;
                Thread.sleep(25);
                if (System.nanoTime() >= deadline) throw failure;
            }
        }
    }

    @Test
    void onlyRecoveryReadsRetryConnectionFailures() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        var disconnected = new SQLException("disconnected", "08006");
        var reads = new AtomicInteger();
        Callable<List<LlmUsageStore.Attempt>> interruptedRead = () -> {
            int attempt = reads.getAndIncrement();
            if (attempt == 0) throw disconnected;
            if (attempt == 1) throw new SQLException("H2 session closed", "90067");
            return List.of();
        };
        assertThat(readAttempts(interruptedRead, true, deadline)).isEmpty();
        assertThat(reads).hasValue(3);
        reads.set(0);
        assertThatThrownBy(() -> readAttempts(interruptedRead, false, deadline)).isSameAs(disconnected);
        reads.set(0);
        assertThatThrownBy(() -> readAttempts(interruptedRead, true, System.nanoTime()))
                .isSameAs(disconnected);
        for (var failure : List.of(new SQLException("syntax", "42000"), new SQLException("unknown"))) {
            reads.set(0);
            assertThatThrownBy(() -> readAttempts(
                            () -> {
                                if (reads.getAndIncrement() == 0) throw failure;
                                return List.of();
                            },
                            true,
                            deadline))
                    .isSameAs(failure);
        }
    }

    @Test
    void warmChatSurvivesDatabaseStopAndFlushesAfterRestart(@TempDir Path directory) throws Exception {
        try (var database = new FileDatabaseProcess(directory)) {
            database.start();
            verifyWarmChatRecovery(database);
        }
    }

    private void verifyWarmChatRecovery(FileDatabaseProcess database) throws Exception {
        int port = database.port;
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
                    "caller", "bootstrap", "caller", Set.of("llm.invoke"), Set.of(team), true, now, now + 3600, null);
            stores.require(LlmCallerStore.class).issue(token, Set.of("model"));
            var humanToken = new ApiTokenRecord(
                    "human-caller",
                    owner.id(),
                    "human",
                    Set.of("llm.invoke"),
                    Set.of(team),
                    false,
                    now,
                    now + 3600,
                    null);
            stores.require(LlmCallerStore.class).issue(humanToken, Set.of("model"));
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
                        bootstrapConfig(),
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
                    database.checkpoint(url);
                    database.stop();
                    assertThat(database.isRunning()).isFalse();
                    long failureDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                    while (System.nanoTime() < failureDeadline && snapshot.refreshFailures() == 0) Thread.sleep(25);
                    assertThat(snapshot.refreshFailures()).isPositive();
                    // Human delegation requires a live authorization store even when the snapshot remains warm.
                    int beforeHuman = calls.get();
                    var humanDuring = gateway.post("/v1/chat/completions", jwt.issueApiToken(humanToken), request);
                    assertThat(humanDuring.statusCode()).as(humanDuring.body()).isEqualTo(503);
                    assertThat(calls).hasValue(beforeHuman);
                    // The normal freshness bound is five seconds; exercise the longer outage window.
                    Thread.sleep(5200);
                    long begin = System.nanoTime();
                    var during = gateway.post("/v1/chat/completions", bearer, request);
                    assertThat(during.statusCode()).as(during.body()).isEqualTo(200);
                    assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin))
                            .isLessThan(5000);
                    assertThat(queue.queued()).isPositive();
                    String requestId =
                            during.headers().firstValue("x-clever-request-id").orElseThrow();
                    long explanationStarted = System.nanoTime();
                    var explanation = gateway.get("/v1/request-explanations?request_id=" + requestId, bearer);
                    assertThat(explanation.statusCode()).as(explanation.body()).isEqualTo(200);
                    assertThat(explanation.body()).contains("completed");
                    assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - explanationStarted))
                            .isLessThan(2000);
                    database.start();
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
                    stores.require(ApiTokenStore.class).revoke(token.jti(), "bootstrap", false, now + 1);
                    awaitRevoked(snapshot, token.jti(), team, "chat");
                    int before = calls.get();
                    assertThat(gateway.post("/v1/chat/completions", bearer, request)
                                    .statusCode())
                            .isEqualTo(401);
                    assertThat(gateway.get("/v1/request-explanations?request_id=" + requestId, bearer)
                                    .statusCode())
                            .isEqualTo(401);
                    assertThat(calls).hasValue(before);
                }
            }
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    void warmVideoSurvivesDatabaseStopAndReplaysBindings(@TempDir Path directory) throws Exception {
        var database = new FileDatabaseProcess(directory);
        database.start();
        int port = database.port;
        String url = "jdbc:h2:tcp://127.0.0.1:" + port + "/video;MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var jwt = new LocalJwtService(Optional.of("test-only-video-tcp-outage-signing-key"));
        try (var upstream = new OpenAiVideoHttpTest.Provider();
                var nativeProvider =
                        new OpenAiVideoHttpTest.NativeProvider(WanVideoWire.ADAPTER, "https://example.com/v.mp4");
                var backend = new JdbcStorageBackend(LlmSnapshotCallerTest.config(url), cipher)) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner-" + UUID.randomUUID(), null, null, "hash", false, List.of());
            String team = identities
                    .createTeam("team-" + UUID.randomUUID(), "", owner.id(), List.of())
                    .id();
            var registry = stores.require(LlmRegistry.class);
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "provider", team, "provider", upstream.endpoint(), "zhipuai", true, true, 0),
                    "video-test-secret");
            registry.createModel(new LlmRegistry.Model(
                    "model", team, "video", "provider", "cogvideox-3", true, 0, LlmRegistry.Capability.VIDEO));
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "native-provider",
                            team,
                            "native-provider",
                            nativeProvider.base(),
                            WanVideoWire.ADAPTER,
                            true,
                            true,
                            0),
                    "video-test-secret");
            registry.createModel(new LlmRegistry.Model(
                    "native-model",
                    team,
                    "nativevideo",
                    "native-provider",
                    nativeProvider.model(),
                    true,
                    0,
                    LlmRegistry.Capability.VIDEO));
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    "caller", "bootstrap", "caller", Set.of("llm.invoke"), Set.of(team), true, now, now + 3600, null);
            stores.require(LlmCallerStore.class).issue(token, Set.of("model", "native-model"));
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            var videoLoader = icu.funkye.clever.persistence.jdbc.JdbcLlmVideoSnapshotLoader.forVerifiedStores(stores);
            var durableUsage = (JdbcLlmUsageStore) stores.require(LlmUsageStore.class);
            var durableJobs = stores.require(LlmJobStore.class);
            try (var snapshot = new BoundedSnapshot<>(
                            loader::load,
                            Duration.ofMillis(100),
                            Duration.ofSeconds(5),
                            JdbcLlmCompositeSnapshotLoader.Snapshot::sameData,
                            Duration.ofSeconds(20));
                    var videoSnapshot = new BoundedSnapshot<>(
                            videoLoader::load,
                            Duration.ofMillis(100),
                            Duration.ofSeconds(5),
                            java.util.Map::equals,
                            Duration.ofSeconds(20));
                    var prices = new LlmPriceSnapshot(durableUsage);
                    var usageQueue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled());
                    var resourceQueue = new LlmResourceWriteQueue(8, Duration.ofSeconds(10));
                    var transport = new ApacheLlmTransport(2, Duration.ofSeconds(3));
                    var adapter = new OpenAiChatAdapter(
                            transport,
                            Duration.ofSeconds(5),
                            65536,
                            65536,
                            PlatformRuntimeMetrics.disabled(),
                            new LlmAsyncUsageStore(durableUsage, usageQueue, prices))) {
                snapshot.start();
                videoSnapshot.start();
                awaitSnapshot(snapshot, null);
                long warmup = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (true) {
                    try {
                        videoSnapshot.get();
                        break;
                    } catch (BoundedSnapshot.SnapshotUnavailableException unavailable) {
                        if (System.nanoTime() >= warmup) throw unavailable;
                        Thread.sleep(25);
                    }
                }
                var auth = new AuthService(
                        bootstrapConfig(),
                        jwt,
                        stores.require(ApiTokenStore.class),
                        identities,
                        new SessionTokenService(stores.require(SessionTokenStore.class)));
                var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
                var access = LlmCallerAccess.fromSystemWithSnapshot(
                        auth,
                        stores.require(LlmCallerStore.class),
                        targets,
                        LlmOidcCallers.disabled(),
                        registry,
                        stores.require(LlmProviderAccountStore.class),
                        snapshot::get,
                        new LlmAsyncUsageStore(durableUsage, usageQueue, prices));
                var local = new LlmLocalVideoStore(durableJobs, resourceQueue, videoSnapshot::get, snapshot::get);
                var router = new Router();
                new OpenAiApi(access, adapter, 65536).register(router, null, durableJobs, targets, local);
                try (var gateway = new NettyHttp1TestServer(router)) {
                    String bearer = jwt.issueApiToken(token);
                    database.checkpoint(url);
                    database.stop();
                    long failureDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (System.nanoTime() < failureDeadline
                            && (snapshot.refreshFailures() == 0 || videoSnapshot.refreshFailures() == 0))
                        Thread.sleep(25);
                    assertThat(snapshot.refreshFailures()).isPositive();
                    assertThat(videoSnapshot.refreshFailures()).isPositive();
                    Thread.sleep(5200);
                    String body = "{\"model\":\"video\",\"prompt\":\"flower\",\"seconds\":\"5\",\"size\":\"1280x720\"}";
                    var created = gateway.post("/v1/videos", bearer, body);
                    assertThat(created.statusCode()).as(created.body()).isEqualTo(200);
                    String id = OpenAiChatJson.JSON
                            .readTree(created.body())
                            .path("id")
                            .asText();
                    assertThat(gateway.get("/v1/videos/" + id, bearer).statusCode())
                            .isEqualTo(200);
                    var nativeCreated =
                            gateway.post("/v1/videos", bearer, body.replace("\"video\"", "\"nativevideo\""));
                    assertThat(nativeCreated.statusCode())
                            .as(nativeCreated.body())
                            .isEqualTo(200);
                    String nativeId = OpenAiChatJson.JSON
                            .readTree(nativeCreated.body())
                            .path("id")
                            .asText();
                    int nativeCalls = nativeProvider.calls.get();
                    assertThat(gateway.get("/v1/videos/" + nativeId, bearer).statusCode())
                            .isEqualTo(503);
                    assertThat(nativeProvider.calls).hasValue(nativeCalls);
                    var heldReservations = new java.util.ArrayList<LlmResourceWriteQueue.Reservation>();
                    LlmResourceWriteQueue.Reservation extra;
                    while ((extra = local.reserve()) != null) heldReservations.add(extra);
                    try {
                        int upstreamBefore = upstream.calls.get();
                        assertThat(gateway.post("/v1/videos", bearer, body).statusCode())
                                .isEqualTo(503);
                        assertThat(upstream.calls).hasValue(upstreamBefore);
                    } finally {
                        heldReservations.forEach(LlmResourceWriteQueue.Reservation::close);
                    }
                    database.start();
                    long recovery = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
                    while (System.nanoTime() < recovery) {
                        try {
                            if (durableJobs
                                    .findBound(team, "video", id)
                                    .map(value -> value.revision() >= 1)
                                    .orElse(false)) break;
                        } catch (Exception unavailable) {
                            /* wait for writer and pool recovery */
                        }
                        Thread.sleep(100);
                    }
                    assertThat(durableJobs
                                    .findBound(team, "video", id)
                                    .orElseThrow()
                                    .revision())
                            .isGreaterThanOrEqualTo(1);
                    while (System.nanoTime() < recovery) {
                        try {
                            if (durableJobs.findBound(team, "video", nativeId).isPresent()
                                    && local.findBound(team, "video", nativeId)
                                            .map(local::bindingConfirmed)
                                            .orElse(false)) break;
                        } catch (Exception unavailable) {
                            /* wait for writer and pool recovery */
                        }
                        Thread.sleep(100);
                    }
                    assertThat(durableJobs.findBound(team, "video", nativeId)).isPresent();
                    var nativeRead = gateway.get("/v1/videos/" + nativeId, bearer);
                    while (nativeRead.statusCode() == 503 && System.nanoTime() < recovery) {
                        Thread.sleep(100);
                        nativeRead = gateway.get("/v1/videos/" + nativeId, bearer);
                    }
                    assertThat(nativeRead.statusCode()).as(nativeRead.body()).isEqualTo(200);
                    stores.require(ApiTokenStore.class).revoke(token.jti(), "bootstrap", false, now + 1);
                    awaitRevoked(snapshot, token.jti(), team, "video");
                    int before = upstream.calls.get();
                    assertThat(gateway.get("/v1/videos/" + id, bearer).statusCode())
                            .isEqualTo(401);
                    assertThat(upstream.calls).hasValue(before);
                }
            }
        } finally {
            database.close();
            assertThat(database.isRunning()).isFalse();
        }
    }

    @Test
    void fileUploadQueuesDuringOutageAndIsUsableAfterOwnershipIsConfirmed(@TempDir Path directory) throws Exception {
        var database = new FileDatabaseProcess(directory);
        database.start();
        int port = database.port;
        String url = "jdbc:h2:tcp://127.0.0.1:" + port + "/files;MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var jwt = new LocalJwtService(Optional.of("test-only-file-tcp-outage-signing-key"));
        try (var upstream = new OpenAiResponsesFilesHttpTest.Provider();
                var backend = new JdbcStorageBackend(LlmSnapshotCallerTest.config(url), cipher)) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner-" + UUID.randomUUID(), null, null, "hash", false, List.of());
            String team = identities
                    .createTeam("team-" + UUID.randomUUID(), "", owner.id(), List.of())
                    .id();
            var registry = stores.require(LlmRegistry.class);
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "provider", team, "provider", upstream.origin("/v1"), "openai", true, true, 0),
                    "secret");
            registry.createModel(new LlmRegistry.Model(
                    "model", team, "files", "provider", "native", true, 0, LlmRegistry.Capability.FILES));
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    "caller", "bootstrap", "caller", Set.of("llm.invoke"), Set.of(team), true, now, now + 3600, null);
            stores.require(LlmCallerStore.class).issue(token, Set.of("model"));
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            var resourceLoader =
                    icu.funkye.clever.persistence.jdbc.JdbcLlmResourceSnapshotLoader.forVerifiedStores(stores);
            var durableUsage = (JdbcLlmUsageStore) stores.require(LlmUsageStore.class);
            var durableFiles = stores.require(LlmFileStore.class);
            try (var snapshot = new BoundedSnapshot<>(
                            loader::load,
                            Duration.ofMillis(100),
                            Duration.ofSeconds(5),
                            JdbcLlmCompositeSnapshotLoader.Snapshot::sameData,
                            Duration.ofSeconds(20));
                    var resources = new BoundedSnapshot<>(
                            resourceLoader::load,
                            Duration.ofMillis(100),
                            Duration.ofSeconds(5),
                            java.util.Objects::equals,
                            Duration.ofSeconds(20));
                    var prices = new LlmPriceSnapshot(durableUsage);
                    var usageQueue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled());
                    var resourceQueue = new LlmResourceWriteQueue(1, Duration.ofSeconds(10));
                    var transport = new ApacheLlmTransport(2, Duration.ofSeconds(3));
                    var adapter = new OpenAiChatAdapter(
                            transport,
                            Duration.ofSeconds(5),
                            65536,
                            65536,
                            PlatformRuntimeMetrics.disabled(),
                            new LlmAsyncUsageStore(durableUsage, usageQueue, prices))) {
                snapshot.start();
                resources.start();
                awaitSnapshot(snapshot, null);
                long warmup = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (true) {
                    try {
                        resources.get();
                        break;
                    } catch (BoundedSnapshot.SnapshotUnavailableException unavailable) {
                        if (System.nanoTime() >= warmup) throw unavailable;
                        Thread.sleep(25);
                    }
                }
                var auth = new AuthService(
                        bootstrapConfig(),
                        jwt,
                        stores.require(ApiTokenStore.class),
                        identities,
                        new SessionTokenService(stores.require(SessionTokenStore.class)));
                var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
                var access = LlmCallerAccess.fromSystemWithSnapshot(
                        auth,
                        stores.require(LlmCallerStore.class),
                        targets,
                        LlmOidcCallers.disabled(),
                        registry,
                        stores.require(LlmProviderAccountStore.class),
                        snapshot::get,
                        new LlmAsyncUsageStore(durableUsage, usageQueue, prices));
                var local = new LlmLocalFileStore(durableFiles, resourceQueue, resources::get, snapshot::get);
                var router = new Router();
                new OpenAiApi(access, adapter, 65536).register(router, local, null, targets, null);
                try (var gateway = new NettyHttp1TestServer(router);
                        var client = java.net.http.HttpClient.newHttpClient()) {
                    String bearer = jwt.issueApiToken(token);
                    var uri = gateway.get("/v1/models", bearer).uri().resolve("/v1/files");
                    database.checkpoint(url);
                    database.stop();
                    long failureDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (System.nanoTime() < failureDeadline
                            && (snapshot.refreshFailures() == 0 || resources.refreshFailures() == 0)) Thread.sleep(25);
                    assertThat(snapshot.refreshFailures()).isPositive();
                    assertThat(resources.refreshFailures()).isPositive();
                    Thread.sleep(5200);
                    var created = client.send(
                            OpenAiResponsesFilesHttpTest.upload(uri, bearer),
                            java.net.http.HttpResponse.BodyHandlers.ofString());
                    assertThat(created.statusCode()).as(created.body()).isEqualTo(200);
                    String id = OpenAiChatJson.JSON
                            .readTree(created.body())
                            .path("id")
                            .asText();
                    assertThat(gateway.get("/v1/files/" + id, bearer).statusCode())
                            .isEqualTo(404);
                    int before = upstream.fileCalls.get();
                    var blocked = client.send(
                            OpenAiResponsesFilesHttpTest.upload(uri, bearer),
                            java.net.http.HttpResponse.BodyHandlers.ofString());
                    assertThat(blocked.statusCode()).as(blocked.body()).isEqualTo(503);
                    assertThat(upstream.fileCalls).hasValue(before);
                    database.start();
                    long recovery = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
                    while (System.nanoTime() < recovery) {
                        try {
                            if (durableFiles.find(team, id).isPresent()
                                    && local.find(team, id).isPresent()) break;
                        } catch (Exception unavailable) {
                            /* wait for writer and pool recovery */
                        }
                        Thread.sleep(100);
                    }
                    assertThat(durableFiles.find(team, id)).isPresent();
                    var list = gateway.get("/v1/files", bearer);
                    while (list.statusCode() == 503 && System.nanoTime() < recovery) {
                        Thread.sleep(100);
                        list = gateway.get("/v1/files", bearer);
                    }
                    assertThat(list.statusCode()).as(list.body()).isEqualTo(200);
                    assertThat(list.body()).contains(id);
                    LlmResourceWriteQueue.Reservation freeSlot;
                    while ((freeSlot = local.reserve()) == null && System.nanoTime() < recovery) Thread.sleep(25);
                    assertThat(freeSlot).isNotNull();
                    freeSlot.close();
                    while (!resources.get().files().containsKey(id) && System.nanoTime() < recovery) Thread.sleep(25);
                    assertThat(resources.get().files()).containsKey(id);
                    long oldAuthFailures = snapshot.refreshFailures();
                    database.checkpoint(url);
                    database.stop();
                    long secondFailure = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (System.nanoTime() < secondFailure && snapshot.refreshFailures() == oldAuthFailures)
                        Thread.sleep(25);
                    assertThat(snapshot.refreshFailures()).isGreaterThan(oldAuthFailures);
                    var deleted = gateway.delete("/v1/files/" + id, bearer);
                    assertThat(deleted.statusCode()).as(deleted.body()).isEqualTo(200);
                    assertThat(gateway.get("/v1/files", bearer).body()).doesNotContain(id);
                    database.start();
                    recovery = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
                    while (System.nanoTime() < recovery) {
                        try {
                            if (durableFiles.find(team, id).isEmpty()) break;
                        } catch (Exception unavailable) {
                            /* wait for delete replay */
                        }
                        Thread.sleep(100);
                    }
                    assertThat(durableFiles.find(team, id)).isEmpty();
                    stores.require(ApiTokenStore.class).revoke(token.jti(), "bootstrap", false, now + 1);
                    awaitRevoked(snapshot, token.jti(), team, "files");
                    assertThat(gateway.get("/v1/files", bearer).statusCode()).isEqualTo(401);
                }
            }
        } finally {
            database.close();
            assertThat(database.isRunning()).isFalse();
        }
    }

    private static CleverConfig bootstrapConfig() throws Exception {
        CleverConfig defaults = CleverConfig.fromSystem();
        var components = CleverConfig.class.getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] values = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
            values[i] = components[i].getName().equals("managementBootstrapToken")
                    ? Optional.of("outage-test-bootstrap")
                    : components[i].getAccessor().invoke(defaults);
        }
        return CleverConfig.class.getDeclaredConstructor(types).newInstance(values);
    }

    /** A separate H2 process makes each outage a real database crash and file reopen. */
    static final class FileDatabaseProcess implements AutoCloseable {
        private final Path directory;
        private final Path output;
        final int port;
        private Process process;

        FileDatabaseProcess(Path directory) throws IOException {
            this.directory = directory;
            this.output = directory.resolve("h2-server.log");
            try (var socket = new ServerSocket()) {
                socket.bind(new InetSocketAddress("127.0.0.1", 0));
                this.port = socket.getLocalPort();
            }
        }

        void start() throws Exception {
            if (process != null) throw new IllegalStateException("H2 process already started");
            Path h2 = Path.of(Server.class
                    .getProtectionDomain()
                    .getCodeSource()
                    .getLocation()
                    .toURI());
            process = new ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin", "java")
                                    .toString(),
                            "-ea",
                            "-cp",
                            h2.toString(),
                            Server.class.getName(),
                            "-tcp",
                            "-tcpPort",
                            Integer.toString(port),
                            "-baseDir",
                            directory.toString(),
                            "-ifNotExists")
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(output.toFile()))
                    .start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (process.isAlive() && !isRunning() && System.nanoTime() < deadline) Thread.sleep(25);
            if (!process.isAlive() || !isRunning()) {
                String diagnostic = Files.exists(output) ? Files.readString(output) : "";
                close();
                throw new AssertionError("H2 process did not start: " + diagnostic);
            }
        }

        void checkpoint(String url) throws Exception {
            // Force committed fixture data to disk before the simulated process crash.
            try (var connection = java.sql.DriverManager.getConnection(url, "sa", "");
                    var statement = connection.createStatement()) {
                statement.execute("CHECKPOINT SYNC");
            }
        }

        void stop() throws Exception {
            if (process == null) return;
            boolean unexpectedExit = !process.isAlive();
            if (!unexpectedExit) process.destroyForcibly();
            if (!process.waitFor(10, TimeUnit.SECONDS)) throw new AssertionError("H2 process did not terminate");
            int exitCode = process.exitValue();
            process = null;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (isRunning() && System.nanoTime() < deadline) Thread.sleep(25);
            if (isRunning()) throw new AssertionError("H2 TCP port remained open after process termination");
            if (unexpectedExit)
                throw new AssertionError(
                        "H2 process exited unexpectedly (" + exitCode + "): " + Files.readString(output));
        }

        boolean isRunning() {
            try (var socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", port), 100);
                return true;
            } catch (IOException unavailable) {
                return false;
            }
        }

        @Override
        public void close() throws Exception {
            stop();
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
            BoundedSnapshot<JdbcLlmCompositeSnapshotLoader.Snapshot> source, String token, String team, String alias)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        while (System.nanoTime() < deadline) {
            try {
                if (source.get().routes().resolve(token, team, alias).isEmpty()) return;
            } catch (BoundedSnapshot.SnapshotUnavailableException ignored) {
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Snapshot did not observe token revocation");
    }
}
