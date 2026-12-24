package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.*;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.*;
import icu.funkye.clever.plugins.*;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.CleverServer;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Real HTTP and WebSocket traffic with a tracked JDBC boundary on every request-facing store. */
class LlmDataPlaneJdbcIsolationTest {
    @Test
    void responsesFilesAndRealtimeNeverBorrowJdbcOnRequestThreads() throws Exception {
        String url = "jdbc:h2:mem:isolation-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var jwt = new LocalJwtService(Optional.of("isolation-test-only-signing-key-987654321"));
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var dispatched = new LinkedBlockingQueue<String>();
        upstream.createContext("/v1/responses", exchange -> {
            try (exchange) {
                dispatched.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] body =
                        """
                        {"id":"resp_native","object":"response","created_at":1,"model":"gpt-4o","status":"completed",
                         "output":[{"type":"message","id":"msg_native","status":"completed","role":"assistant",
                          "content":[{"type":"output_text","text":"Read."}]}],
                         "usage":{"input_tokens":2,"output_tokens":1,"total_tokens":3}}
                        """
                                .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        upstream.start();
        try (var realtimeSupplier = new LlmRealtimeSocketTest.Supplier();
                var funSupplier = new LlmRealtimeSocketTest.Supplier(LlmFunAsrWire.PATH, false);
                var backend = new JdbcStorageBackend(LlmSnapshotCallerTest.config(url), cipher)) {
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
                            "responses-provider",
                            team,
                            "response",
                            "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1",
                            "openai",
                            true,
                            true,
                            0),
                    "secret");
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "fun-provider",
                            team,
                            "fun",
                            funSupplier.base().resolve("/api/v1").toString(),
                            LlmFunAsrWire.CHINA_ADAPTER,
                            true,
                            true,
                            0),
                    "secret");
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "realtime-provider",
                            team,
                            "realtime",
                            realtimeSupplier.base().toString(),
                            "openai",
                            true,
                            true,
                            0),
                    "secret");
            var response = new LlmRegistry.Model(
                    "response-model",
                    team,
                    "respond",
                    "responses-provider",
                    "gpt-4o",
                    true,
                    0,
                    LlmRegistry.Capability.RESPONSES);
            var filesModel = new LlmRegistry.Model(
                    "files-model",
                    team,
                    "files",
                    "responses-provider",
                    "gpt-4o",
                    true,
                    0,
                    LlmRegistry.Capability.FILES);
            var realtimeModel = new LlmRegistry.Model(
                    "realtime-model",
                    team,
                    "realtime",
                    "realtime-provider",
                    "supplier",
                    true,
                    0,
                    LlmRegistry.Capability.REALTIME);
            var funModel = new LlmRegistry.Model(
                    "fun-model", team, "fun", "fun-provider", "supplier", true, 0, LlmRegistry.Capability.FUN_ASR);
            registry.createModel(response);
            registry.createModel(filesModel);
            registry.createModel(realtimeModel);
            registry.createModel(funModel);
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    "caller", "bootstrap", "caller", Set.of("llm.invoke"), Set.of(team), true, now, now + 3600, null);
            stores.require(LlmCallerStore.class)
                    .issue(token, Set.of(response.id(), filesModel.id(), realtimeModel.id(), funModel.id()));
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
            stores.require(LlmCallerStore.class).issue(humanToken, Set.of(realtimeModel.id()));
            String handle = "file-" + UUID.randomUUID().toString().replace("-", "");
            stores.require(LlmFileStore.class)
                    .insert(new LlmFileStore.Entry(
                            handle,
                            team,
                            filesModel.name(),
                            filesModel.id(),
                            filesModel.providerId(),
                            0,
                            "provider-file",
                            "input.pdf",
                            "user_data",
                            10,
                            now,
                            "processed",
                            null));

            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            stores.require(PluginRuntimeStore.class).setGloballyEnabled(false, "test");
            var resourceLoader = JdbcLlmResourceSnapshotLoader.forVerifiedStores(stores);
            var tracker = new JdbcTracker(
                    JdbcCompositeSnapshotStoreDomain.verify(stores).primary());
            // Every request-facing JDBC store uses the same tracked DataSource. The production loader
            // retains the authoritative DataSource required by the verified-domain security fence.
            var trackedRegistry = new JdbcLlmRegistry(tracker.source, cipher);
            var trackedAccounts = new JdbcLlmProviderAccountStore(tracker.source, cipher);
            var trackedIdentity = new JdbcIdentityStore(tracker.source);
            var trackedTokens = new JdbcApiTokenStore(tracker.source);
            var trackedSessions = new JdbcSessionTokenStore(tracker.source);
            var trackedUsage = new JdbcLlmUsageStore(tracker.source);
            var billingClock = new java.util.concurrent.atomic.AtomicLong(1);
            var billing = new LlmBillingHealth(1000, billingClock::get);
            var usd = LlmSpendStore.Currency.USD;
            var one = java.math.BigDecimal.ONE;
            trackedUsage
                    .spend()
                    .replacePricing(
                            response.providerId(),
                            response.providerModel(),
                            0,
                            new LlmSpendStore.Price(usd, one, null, one, one));
            trackedUsage
                    .spend()
                    .replaceScopedBudget(
                            team,
                            LlmSpendStore.Scope.PROVIDER,
                            response.providerId(),
                            new LlmSpendStore.ScopedBudget(0, usd, one, LlmSpendStore.Enforcement.BLOCK, List.of()));
            var trackedFiles = new JdbcLlmFileStore(tracker.source);
            var trackedJobs = new JdbcLlmJobStore(tracker.source);
            var trackedPluginRuntime = new JdbcPluginRuntimeStore(tracker.source);
            var hookCalls = new AtomicInteger();
            var plugin = new CleverPlugin() {
                public String name() {
                    return "llm-jdbc-boundary";
                }

                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.HTTP_PRE_REQUEST, PluginHook.HTTP_POST_REQUEST);
                }

                public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
                    hookCalls.incrementAndGet();
                    return PluginDecision.allow(context.headers());
                }

                public PluginDecision onHttpPostRequest(HttpPostRequestContext context) {
                    hookCalls.incrementAndGet();
                    return PluginDecision.allow(context.responseHeaders());
                }
            };
            try (var snapshot = new BoundedSnapshot<>(
                            loader::load,
                            Duration.ofMillis(100),
                            Duration.ofSeconds(5),
                            JdbcLlmCompositeSnapshotLoader.Snapshot::sameData,
                            Duration.ofSeconds(20),
                            JdbcLlmCompositeSnapshotLoader.Snapshot::preparePublication);
                    var resources = new BoundedSnapshot<>(
                            resourceLoader::load,
                            Duration.ofMillis(100),
                            Duration.ofSeconds(5),
                            java.util.Objects::equals,
                            Duration.ofSeconds(20));
                    var prices = new LlmPriceSnapshot(trackedUsage);
                    var usageQueue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled());
                    var resourceQueue = new LlmResourceWriteQueue(32, Duration.ofSeconds(10));
                    var async = new LlmAsyncUsageStore(trackedUsage, usageQueue, prices, null, billing, null);
                    var plugins = new PluginPipeline(
                            new PluginRegistry(true, List.of(plugin), trackedPluginRuntime),
                            new PluginExecutionSettings(Duration.ofSeconds(1)));
                    var transport = new ApacheLlmTransport(2, Duration.ofSeconds(3));
                    var adapter = new OpenAiChatAdapter(
                            transport, Duration.ofSeconds(5), 65536, 65536, PlatformRuntimeMetrics.disabled(), async)) {
                snapshot.start();
                resources.start();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (true) {
                    try {
                        snapshot.get();
                        resources.get();
                        break;
                    } catch (BoundedSnapshot.SnapshotUnavailableException waiting) {
                        if (System.nanoTime() >= deadline) throw waiting;
                        Thread.sleep(25);
                    }
                }
                var auth = new AuthService(
                        bootstrapConfig(),
                        jwt,
                        trackedTokens,
                        trackedIdentity,
                        new SessionTokenService(trackedSessions));
                var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
                var callers = LlmCallerAccess.fromSystemWithSnapshot(
                        auth,
                        trackedRegistry,
                        targets,
                        LlmOidcCallers.disabled(),
                        trackedRegistry,
                        trackedAccounts,
                        snapshot::get,
                        async);
                var files = new LlmLocalFileStore(trackedFiles, resourceQueue, resources::get, snapshot::get);
                var jobs =
                        new LlmLocalJobStore(trackedJobs, trackedFiles, resourceQueue, resources::get, snapshot::get);
                var router = new Router(PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled(), plugins);
                LlmHttpPluginSnapshot.configure(router, plugins, snapshot::get);
                new OpenAiApi(callers, adapter, 65536, cipher).register(router, files, jobs, targets, jobs);
                int port;
                try (var socket = new ServerSocket(0)) {
                    port = socket.getLocalPort();
                }
                var rejectUpgrade = new AtomicBoolean();
                try (var realtime = new LlmRealtime(
                                callers,
                                targets,
                                async,
                                PlatformRuntimeMetrics.disabled(),
                                Duration.ofSeconds(3),
                                Duration.ofMinutes(1),
                                Duration.ofMinutes(1),
                                Duration.ofMinutes(1),
                                1,
                                LlmRealtimeBinaryPolicy.parse(team + "/realtime-model@0/realtime-provider@0"),
                                new AzureOpenAi(transport));
                        var gateway = new CleverServer(
                                serverConfig(url, port), router, PlatformRuntimeMetrics.disabled(), (request, peer) -> {
                                    var result = realtime.open(request, peer);
                                    if (request.path().equals(LlmFunAsrWire.PATH) && rejectUpgrade.getAndSet(false)) {
                                        try {
                                            stores.require(PluginRuntimeStore.class)
                                                    .setGloballyEnabled(true, "test");
                                            awaitPluginState(snapshot, true);
                                        } catch (Exception error) {
                                            throw new IllegalStateException(error);
                                        }
                                    }
                                    return result;
                                });
                        var client = HttpClient.newHttpClient()) {
                    gateway.start();
                    // Positive control confirms the probe catches a real request-thread borrow.
                    tracker.monitor.set(true);
                    try (var ignored = tracker.source.getConnection()) {}
                    assertThat(tracker.disallowed).hasSize(1);
                    tracker.disallowed.clear();
                    String bearer = jwt.issueApiToken(token);
                    var post = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/responses"))
                            .header("Authorization", "Bearer " + bearer)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(
                                    "{\"model\":\"respond\",\"input\":[{\"role\":\"user\",\"content\":[{\"type\":\"input_file\",\"file_id\":\""
                                            + handle + "\"}]}]}"))
                            .timeout(Duration.ofSeconds(10))
                            .build();
                    billing.failed();
                    billingClock.addAndGet(1000);
                    var unavailable = client.send(post, HttpResponse.BodyHandlers.ofString());
                    assertThat(unavailable.statusCode()).as(unavailable.body()).isEqualTo(503);
                    assertThat(unavailable.body()).contains("budget_unverified");
                    assertThat(unavailable.headers().firstValue("cache-control"))
                            .contains("no-store");
                    assertThat(dispatched).isEmpty();
                    billing.delivered();
                    var result = client.send(post, HttpResponse.BodyHandlers.ofString());
                    assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
                    assertThat(dispatched.poll(5, TimeUnit.SECONDS))
                            .contains("provider-file")
                            .doesNotContain(handle);
                    var events = new LinkedBlockingQueue<String>();
                    var binaryReply = new CompletableFuture<byte[]>();
                    var ws = client.newWebSocketBuilder()
                            .header("Authorization", "Bearer " + bearer)
                            .buildAsync(
                                    URI.create("ws://127.0.0.1:" + port + "/v1/realtime?model=realtime"),
                                    new WebSocket.Listener() {
                                        @Override
                                        public void onOpen(WebSocket webSocket) {
                                            webSocket.request(1);
                                        }

                                        @Override
                                        public CompletionStage<?> onBinary(
                                                WebSocket webSocket, ByteBuffer data, boolean last) {
                                            byte[] bytes = new byte[data.remaining()];
                                            data.get(bytes);
                                            binaryReply.complete(bytes);
                                            webSocket.request(1);
                                            return null;
                                        }

                                        @Override
                                        public CompletionStage<?> onText(
                                                WebSocket webSocket, CharSequence data, boolean last) {
                                            events.add(data.toString());
                                            webSocket.request(1);
                                            return CompletableFuture.completedFuture(null);
                                        }
                                    })
                            .get(10, TimeUnit.SECONDS);
                    assertThat(realtimeSupplier.opened.poll(5, TimeUnit.SECONDS))
                            .isNotNull();
                    assertThat(events.poll(5, TimeUnit.SECONDS)).contains("session.created");
                    byte[] audio = {0, (byte) 0xff, 0x41, (byte) 0x80};
                    ws.sendBinary(ByteBuffer.wrap(audio), true).get(5, TimeUnit.SECONDS);
                    assertThat(realtimeSupplier.binary.poll(5, TimeUnit.SECONDS))
                            .containsExactly(audio);
                    realtimeSupplier.send(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(new byte[] {42})));
                    assertThat(binaryReply.get(5, TimeUnit.SECONDS)).containsExactly((byte) 42);
                    ws.sendText("{\"type\":\"response.create\"}", true).get(5, TimeUnit.SECONDS);
                    assertThat(realtimeSupplier.inbound.poll(5, TimeUnit.SECONDS))
                            .contains("response.create");
                    realtimeSupplier.send(
                            new TextWebSocketFrame(
                                    "{\"type\":\"response.done\",\"response\":{\"id\":\"resp-a\",\"usage\":{\"input_tokens\":2,\"output_tokens\":1,\"total_tokens\":3}}}"));
                    assertThat(events.poll(5, TimeUnit.SECONDS)).contains("response.done");
                    ws.sendClose(1000, "done").get(5, TimeUnit.SECONDS);
                    assertThat(realtimeSupplier.disconnected.poll(5, TimeUnit.SECONDS))
                            .isNotNull();
                    var inspector = (JdbcLlmUsageStore) stores.require(LlmUsageStore.class);
                    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    LlmUsageStore.Aggregate settled;
                    do {
                        settled = inspector.aggregate(team, token.jti(), realtimeModel.id());
                        if (settled.attempts() == 1 && settled.pending() == 0) break;
                        Thread.sleep(25);
                    } while (System.nanoTime() < until);
                    assertThat(settled.attempts()).isOne();
                    assertThat(settled.pending()).isZero();
                    assertThat(settled.total()).isEqualByComparingTo("3");
                    assertThat(hookCalls).hasValue(0);
                    var funUri = URI.create("ws://127.0.0.1:" + port + LlmFunAsrWire.PATH);
                    rejectUpgrade.set(true);
                    try {
                        client.newWebSocketBuilder()
                                .header("Authorization", "Bearer " + bearer)
                                .buildAsync(funUri, new WebSocket.Listener() {})
                                .get(10, TimeUnit.SECONDS);
                        throw new AssertionError("Stale Fun-ASR handshake was accepted");
                    } catch (java.util.concurrent.ExecutionException rejected) {
                        assertThat(rejected.getCause()).isInstanceOf(java.net.http.WebSocketHandshakeException.class);
                        assertThat(((java.net.http.WebSocketHandshakeException) rejected.getCause())
                                        .getResponse()
                                        .statusCode())
                                .isEqualTo(503);
                    }
                    var funEvents = new LinkedBlockingQueue<String>();
                    var funSocket = client.newWebSocketBuilder()
                            .header("Authorization", "Bearer " + bearer)
                            .buildAsync(funUri, new WebSocket.Listener() {
                                public void onOpen(WebSocket socket) {
                                    socket.request(1);
                                }

                                public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
                                    funEvents.add(data.toString());
                                    socket.request(1);
                                    return CompletableFuture.completedFuture(null);
                                }
                            })
                            .get(10, TimeUnit.SECONDS);
                    assertThat(hookCalls).hasValue(1);
                    stores.require(PluginRuntimeStore.class).setGloballyEnabled(false, "test");
                    awaitPluginState(snapshot, false);
                    funSocket
                            .sendText(
                                    "{\"header\":{\"action\":\"run-task\",\"task_id\":\"task-one\",\"streaming\":\"duplex\"},\"payload\":{\"task_group\":\"audio\",\"task\":\"asr\",\"function\":\"recognition\",\"model\":\"fun\"}}",
                                    true)
                            .get(5, TimeUnit.SECONDS);
                    assertThat(funEvents.poll(5, TimeUnit.SECONDS)).contains("task-failed");
                    assertThat(funSupplier.opened.poll(1, TimeUnit.SECONDS)).isNull();
                    funSocket.abort();
                    int secondPort;
                    try (var socket = new ServerSocket(0)) {
                        secondPort = socket.getLocalPort();
                    }
                    var closedAfterUpgrade = new CompletableFuture<Integer>();
                    try (var closingRealtime = new LlmRealtime(
                                    callers,
                                    targets,
                                    async,
                                    PlatformRuntimeMetrics.disabled(),
                                    Duration.ofSeconds(3),
                                    Duration.ofMinutes(1),
                                    Duration.ofMinutes(1),
                                    Duration.ofSeconds(5),
                                    1,
                                    LlmRealtimeBinaryPolicy.parse(null),
                                    new AzureOpenAi(transport));
                            var closingGateway = new CleverServer(
                                    serverConfig(url, secondPort),
                                    router,
                                    PlatformRuntimeMetrics.disabled(),
                                    (request, peer) -> {
                                        var closingResult = closingRealtime.open(request, peer);
                                        if (closingResult.session() != null) closingRealtime.close();
                                        return closingResult;
                                    })) {
                        closingGateway.start();
                        var closingSocket = client.newWebSocketBuilder()
                                .header("Authorization", "Bearer " + bearer)
                                .buildAsync(
                                        URI.create("ws://127.0.0.1:" + secondPort + LlmFunAsrWire.PATH),
                                        new WebSocket.Listener() {
                                            public void onOpen(WebSocket socket) {
                                                socket.request(1);
                                            }

                                            public CompletionStage<?> onClose(
                                                    WebSocket socket, int status, String reason) {
                                                closedAfterUpgrade.complete(status);
                                                return CompletableFuture.completedFuture(null);
                                            }
                                        })
                                .get(10, TimeUnit.SECONDS);
                        assertThat(closedAfterUpgrade.get(5, TimeUnit.SECONDS)).isEqualTo(1001);
                        closingSocket.abort();
                    }
                    var realtimeUri = URI.create("ws://127.0.0.1:" + port + "/v1/realtime?model=realtime");
                    var policyEvents = new LinkedBlockingQueue<String>();
                    var policyClosed = new CompletableFuture<Integer>();
                    var policySocket = openRealtime(client, realtimeUri, bearer, policyEvents, policyClosed);
                    assertThat(realtimeSupplier.opened.poll(5, TimeUnit.SECONDS))
                            .isNotNull();
                    assertThat(policyEvents.poll(5, TimeUnit.SECONDS)).contains("session.created");
                    stores.require(PluginRuntimeStore.class).setGloballyEnabled(true, "test");
                    awaitPluginState(snapshot, true);
                    policySocket
                            .sendText("{\"type\":\"response.create\"}", true)
                            .get(5, TimeUnit.SECONDS);
                    assertThat(policyClosed.get(5, TimeUnit.SECONDS)).isEqualTo(1011);
                    assertThat(realtimeSupplier.disconnected.poll(5, TimeUnit.SECONDS))
                            .isNotNull();
                    assertThat(realtimeSupplier.inbound.poll(1, TimeUnit.SECONDS))
                            .isNull();
                    policySocket.abort();
                    until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    do {
                        settled = inspector.aggregate(team, token.jti(), realtimeModel.id());
                        if (settled.attempts() == 2 && settled.pending() == 0) break;
                        Thread.sleep(25);
                    } while (System.nanoTime() < until);
                    assertThat(settled.attempts()).isEqualTo(2);
                    assertThat(settled.pending()).isZero();
                    stores.require(PluginRuntimeStore.class).setGloballyEnabled(false, "test");
                    awaitPluginState(snapshot, false);

                    var revokeEvents = new LinkedBlockingQueue<String>();
                    var revokedClosed = new CompletableFuture<Integer>();
                    var revokedSocket = openRealtime(client, realtimeUri, bearer, revokeEvents, revokedClosed);
                    assertThat(realtimeSupplier.opened.poll(5, TimeUnit.SECONDS))
                            .isNotNull();
                    assertThat(revokeEvents.poll(5, TimeUnit.SECONDS)).contains("session.created");
                    assertThat(stores.require(ApiTokenStore.class)
                                    .revoke(
                                            token.jti(),
                                            token.subject(),
                                            false,
                                            Instant.now().getEpochSecond()))
                            .isTrue();
                    var models = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/models"))
                            .header("Authorization", "Bearer " + bearer)
                            .GET()
                            .build();
                    long revokeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    int modelStatus;
                    do {
                        modelStatus = client.send(models, HttpResponse.BodyHandlers.ofString())
                                .statusCode();
                        if (modelStatus == 401) break;
                        Thread.sleep(25);
                    } while (System.nanoTime() < revokeDeadline);
                    assertThat(modelStatus).isEqualTo(401);
                    revokedSocket
                            .sendText("{\"type\":\"response.create\"}", true)
                            .get(5, TimeUnit.SECONDS);
                    assertThat(revokedClosed.get(5, TimeUnit.SECONDS)).isEqualTo(1008);
                    assertThat(realtimeSupplier.disconnected.poll(5, TimeUnit.SECONDS))
                            .isNotNull();
                    assertThat(realtimeSupplier.inbound.poll(1, TimeUnit.SECONDS))
                            .isNull();
                    revokedSocket.abort();
                    until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    do {
                        settled = inspector.aggregate(team, token.jti(), realtimeModel.id());
                        if (settled.attempts() == 3 && settled.pending() == 0) break;
                        Thread.sleep(25);
                    } while (System.nanoTime() < until);
                    assertThat(settled.attempts()).isEqualTo(3);
                    assertThat(settled.pending()).isZero();
                    assertThat(tracker.background).hasPositiveValue();
                    assertThat(tracker.disallowed)
                            .as("request and event-loop JDBC borrows")
                            .isEmpty();
                    tracker.monitor.set(false);

                    // Human delegation intentionally consults JDBC; test it separately from the
                    // bootstrap request-thread isolation assertion above.
                    String humanBearer = jwt.issueApiToken(humanToken);
                    var humanEvents = new LinkedBlockingQueue<String>();
                    var humanClosed = new CompletableFuture<Integer>();
                    var humanSocket = openRealtime(client, realtimeUri, humanBearer, humanEvents, humanClosed);
                    assertThat(realtimeSupplier.opened.poll(5, TimeUnit.SECONDS))
                            .isNotNull();
                    assertThat(humanEvents.poll(5, TimeUnit.SECONDS)).contains("session.created");
                    assertThat(stores.require(ApiTokenStore.class)
                                    .revoke(
                                            humanToken.jti(),
                                            humanToken.subject(),
                                            false,
                                            Instant.now().getEpochSecond()))
                            .isTrue();
                    humanSocket.sendText("{\"type\":\"response.create\"}", true).get(5, TimeUnit.SECONDS);
                    assertThat(humanClosed.get(5, TimeUnit.SECONDS)).isEqualTo(1008);
                    assertThat(realtimeSupplier.disconnected.poll(5, TimeUnit.SECONDS))
                            .isNotNull();
                    assertThat(realtimeSupplier.inbound.poll(1, TimeUnit.SECONDS))
                            .isNull();
                    humanSocket.abort();
                }
            }
        } finally {
            upstream.stop(0);
        }
    }

    private static WebSocket openRealtime(
            HttpClient client,
            URI uri,
            String bearer,
            LinkedBlockingQueue<String> events,
            CompletableFuture<Integer> closed)
            throws Exception {
        return client.newWebSocketBuilder()
                .header("Authorization", "Bearer " + bearer)
                .buildAsync(uri, new WebSocket.Listener() {
                    public void onOpen(WebSocket socket) {
                        socket.request(1);
                    }

                    public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
                        events.add(data.toString());
                        socket.request(1);
                        return CompletableFuture.completedFuture(null);
                    }

                    public CompletionStage<?> onClose(WebSocket socket, int status, String reason) {
                        closed.complete(status);
                        return CompletableFuture.completedFuture(null);
                    }
                })
                .get(10, TimeUnit.SECONDS);
    }

    private static void awaitPluginState(
            BoundedSnapshot<JdbcLlmCompositeSnapshotLoader.Snapshot> snapshot, boolean enabled) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            if (Boolean.valueOf(enabled).equals(snapshot.get().pluginRuntime().globallyEnabled())) return;
            Thread.sleep(25);
        }
        throw new AssertionError("Plugin state was not observed");
    }

    private static CleverConfig serverConfig(String url, int port) throws Exception {
        CleverConfig defaults = LlmSnapshotCallerTest.config(url);
        var components = CleverConfig.class.getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] values = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
            values[i] = switch (components[i].getName()) {
                case "host" -> "127.0.0.1";
                case "tcpPort" -> port;
                case "workerThreads" -> 2;
                case "http3Enabled", "h2cEnabled" -> false;
                case "tlsCert", "tlsKey" -> Optional.empty();
                default -> components[i].getAccessor().invoke(defaults);
            };
        }
        return CleverConfig.class.getDeclaredConstructor(types).newInstance(values);
    }

    static CleverConfig bootstrapConfig() throws Exception {
        var defaults = CleverConfig.fromSystem();
        var components = CleverConfig.class.getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] values = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
            values[i] = components[i].getName().equals("managementBootstrapToken")
                    ? Optional.of("test-only-bootstrap-anchor")
                    : components[i].getAccessor().invoke(defaults);
        }
        return CleverConfig.class.getDeclaredConstructor(types).newInstance(values);
    }

    private static final class JdbcTracker {
        final AtomicBoolean monitor = new AtomicBoolean();
        final AtomicInteger background = new AtomicInteger();
        final List<String> disallowed = new CopyOnWriteArrayList<>();
        final DataSource source;

        JdbcTracker(DataSource delegate) {
            source = (DataSource) Proxy.newProxyInstance(
                    DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                        if (method.getName().equals("getConnection") && monitor.get()) {
                            String thread = Thread.currentThread().getName();
                            if (thread.equals("clever-llm-usage-writes")
                                    || thread.equals("clever-llm-resource-writes")
                                    || thread.equals("clever-llm-explanation-lookup")
                                    || thread.equals("clever-llm-price-snapshot")) {
                                if (thread.equals("clever-llm-usage-writes")) background.incrementAndGet();
                            } else
                                disallowed.add(thread + " "
                                        + java.util.Arrays.toString(
                                                Thread.currentThread().getStackTrace()));
                        }
                        try {
                            return method.invoke(delegate, args);
                        } catch (InvocationTargetException error) {
                            throw error.getCause();
                        }
                    });
        }
    }
}
