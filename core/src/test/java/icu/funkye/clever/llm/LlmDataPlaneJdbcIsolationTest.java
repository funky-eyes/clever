package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.*;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.*;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.CleverServer;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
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
            registry.createModel(response);
            registry.createModel(filesModel);
            registry.createModel(realtimeModel);
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    "caller", "bootstrap", "caller", Set.of("llm.invoke"), Set.of(team), true, now, now + 3600, null);
            stores.require(LlmCallerStore.class)
                    .issue(token, Set.of(response.id(), filesModel.id(), realtimeModel.id()));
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
            var trackedFiles = new JdbcLlmFileStore(tracker.source);
            var trackedJobs = new JdbcLlmJobStore(tracker.source);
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
                    var prices = new LlmPriceSnapshot(trackedUsage);
                    var usageQueue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled());
                    var resourceQueue = new LlmResourceWriteQueue(32, Duration.ofSeconds(10));
                    var async = new LlmAsyncUsageStore(trackedUsage, usageQueue, prices);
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
                var router = new Router();
                new OpenAiApi(callers, adapter, 65536, cipher).register(router, files, jobs, targets, jobs);
                int port;
                try (var socket = new ServerSocket(0)) {
                    port = socket.getLocalPort();
                }
                try (var realtime = new LlmRealtime(
                                callers,
                                targets,
                                async,
                                PlatformRuntimeMetrics.disabled(),
                                Duration.ofSeconds(3),
                                transport);
                        var gateway = new CleverServer(
                                serverConfig(url, port), router, PlatformRuntimeMetrics.disabled(), realtime);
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
                    var result = client.send(post, HttpResponse.BodyHandlers.ofString());
                    assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
                    assertThat(dispatched.poll(5, TimeUnit.SECONDS))
                            .contains("provider-file")
                            .doesNotContain(handle);
                    var events = new LinkedBlockingQueue<String>();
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
                    assertThat(tracker.background).hasPositiveValue();
                    assertThat(tracker.disallowed)
                            .as("request and event-loop JDBC borrows")
                            .isEmpty();
                    tracker.monitor.set(false);
                }
            }
        } finally {
            upstream.stop(0);
        }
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

    private static CleverConfig bootstrapConfig() throws Exception {
        CleverConfig defaults = CleverConfig.fromSystem();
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
                            } else disallowed.add(thread);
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
