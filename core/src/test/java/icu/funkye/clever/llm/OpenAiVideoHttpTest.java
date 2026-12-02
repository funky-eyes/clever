package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.SpanData;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmJobStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;

class OpenAiVideoHttpTest {
    private static final String VIDEOS = "/v1/videos";
    private static final String MODEL = "cogvideox-3";
    private static final String SECRET = "video-test-secret";
    private static final String REQUEST =
            """
            {"model":"video","prompt":"一朵花绽放","seconds":"5","size":"1280x720"}
            """;
    private static final String NATIVE_ID = "provider-video-id";
    private static final LocalJwtService JWT =
            new LocalJwtService(Optional.of("video-fixture-jwt-signing-key-long-enough"));
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final int LIMIT = 8192;
    private static final PlatformRuntimeMetrics METRICS = PlatformRuntimeMetrics.disabled();

    @Test
    @Timeout(30)
    void keepsVideoBoundToTheOriginalGrantAndPersistedTerminalState() throws Exception {
        var recorded = new AtomicReference<SpanData>();
        try (var tracer = new TelemetryTracer(true, 1.0, recorded::set);
                var provider = new Provider();
                var db = database();
                var transport = new ApacheLlmTransport(2, TIMEOUT);
                var adapter =
                        new OpenAiChatAdapter(transport, TIMEOUT, LIMIT, LIMIT, METRICS, new JdbcLlmUsageStore(db))) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var user = identities.createUser("video-owner", null, null, "hash", false, List.of());
            String owner = identities
                    .createTeam("video-owner-team", "", user.id(), List.of())
                    .id();
            String other = identities
                    .createTeam("video-other-team", "", user.id(), List.of())
                    .id();
            var registry = new JdbcLlmRegistry(db, cipher());
            var target = new LlmRegistry.Provider(
                    id(), owner, "video-provider", provider.endpoint(), "zhipuai", true, true, 0);
            registry.createProvider(target, SECRET);
            var model = new LlmRegistry.Model(
                    id(), owner, "video", target.id(), MODEL, true, 0, LlmRegistry.Capability.VIDEO);
            registry.createModel(model);
            var chatProvider = new LlmRegistry.Provider(
                    id(), owner, "chat-provider", provider.endpoint(), "openai", true, true, 0);
            registry.createProvider(chatProvider, SECRET);
            var chat = new LlmRegistry.Model(id(), owner, "chat", chatProvider.id(), "chat-model", true, 0);
            registry.createModel(chat);

            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    JWT,
                    new JdbcApiTokenStore(db),
                    identities,
                    new SessionTokenService(new JdbcSessionTokenStore(db)));
            String submitter = issue(registry, user.id(), owner, Set.of(model.id(), chat.id()));
            String peer = issue(registry, user.id(), owner, Set.of(model.id()));
            String foreign = issue(registry, user.id(), other, Set.of());
            String restricted = issue(registry, user.id(), owner, Set.of(chat.id()));
            var jobStore = new JdbcLlmJobStore(db);
            var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var router = new Router();
            new OpenAiApi(new LlmCallerAccess(auth, registry, policy), adapter, LIMIT, LIMIT, null, tracer)
                    .register(router, null, jobStore, policy);
            try (var gateway = new NettyHttp1TestServer(router)) {
                error(gateway.post(VIDEOS, null, REQUEST), 401, null);
                error(gateway.post(VIDEOS + "?unexpected=1", submitter, REQUEST), 400, null);
                error(gateway.post(VIDEOS, submitter, REQUEST.replace("\"video\"", "\"chat\"")), 400, null);
                error(gateway.post(VIDEOS, restricted, REQUEST), 403, null);
                assertThat(provider.calls).hasValue(0);

                var created = gateway.post(
                        VIDEOS, submitter, REQUEST, Map.of("x-caller-private", List.of("not-provider-credential")));
                String publicId = body(created, 200).path("id").stringValue(null);
                assertThat(OpenAiVideoWire.publicId(publicId)).isTrue();
                assertThat(created.body()).doesNotContain(NATIVE_ID, SECRET, "一朵花绽放");
                assertThat(recorded.get().attributes())
                        .containsEntry("gen_ai.provider.name", "zhipuai")
                        .containsEntry("gen_ai.operation.name", "video")
                        .containsEntry("clever.llm.outcome", "success");
                assertThat(body(created, 200).path("status").stringValue(null)).isEqualTo("queued");
                assertThat(provider.submission.get())
                        .isEqualTo(JSON.readTree(
                                """
                        {"model":"cogvideox-3","prompt":"一朵花绽放","duration":5,"size":"1280x720",
                          "request_id":"%s"}
                        """
                                        .formatted(OpenAiVideoWire.requestId(publicId))));
                assertThat(new JdbcLlmUsageStore(db)
                                .diagnostics(
                                        owner,
                                        created.headers()
                                                .firstValue("x-clever-request-id")
                                                .orElseThrow()))
                        .extracting(LlmUsageStore.Attempt::operation)
                        .containsExactly("VIDEO");
                String path = VIDEOS + "/" + publicId;
                error(gateway.get(path, foreign), 404, "video_not_found");
                error(gateway.get(path + "/content", restricted), 403, null);
                error(gateway.get(VIDEOS + "/" + NATIVE_ID, submitter), 404, "video_not_found");
                error(gateway.get(path + "/content?variant=thumbnail", peer), 400, null);
                assertThat(provider.calls).hasValue(1);

                assertThat(body(gateway.get(path, peer), 200).path("status").stringValue(null))
                        .isEqualTo("in_progress");
                error(gateway.get(path + "/content?variant=video", peer), 409, "video_not_ready");
                provider.taskStatus.set("FAIL");
                var failed = body(gateway.get(path, peer), 200);
                assertThat(failed.path("status").stringValue(null)).isEqualTo("failed");
                assertThat(failed.path("error").path("code").stringValue(null)).isEqualTo("video_generation_failed");
                provider.taskStatus.set("SUCCESS");
                int idle = provider.calls.get();
                assertThat(body(gateway.get(path, submitter), 200)).isEqualTo(failed);
                error(gateway.get(path + "/content", submitter), 404, "video_asset_not_found");
                assertThat(provider.calls).hasValue(idle);

                persistExpired(jobStore, model, owner, target);
                error(
                        gateway.get(VIDEOS + "/video_00000000000000000000000000000000/content", peer),
                        404,
                        "video_not_found");
                assertThat(provider.calls).hasValue(idle);

                provider.nextId.set("invalid/provider-id");
                var rejected = gateway.post(VIDEOS, submitter, REQUEST);
                error(rejected, 502, null);
                assertThat(provider.calls).hasValue(idle + 1);
                assertThat(new JdbcLlmUsageStore(db)
                                .diagnostics(
                                        owner,
                                        rejected.headers()
                                                .firstValue("x-clever-request-id")
                                                .orElseThrow()))
                        .extracting(LlmUsageStore.Attempt::outcome)
                        .containsExactly(PlatformRuntimeMetrics.LlmStreamOutcome.UPSTREAM_ERROR.name());

                var quotas = new JdbcLlmQuotaStore(db);
                quotas.replace(
                        owner,
                        LlmQuotaStore.Scope.MODEL,
                        model.id(),
                        0,
                        new LlmQuotaStore.Limits(1L, null, null, null));
                provider.nextId.set("next-provider-id");
                provider.taskStatus.set("PROCESSING");
                var next = body(gateway.post(VIDEOS, submitter, REQUEST), 200);
                String nextPath = VIDEOS + "/" + next.path("id").stringValue(null);
                int submitted = provider.calls.get();
                error(gateway.post(VIDEOS, peer, REQUEST), 429, "quota_exceeded");
                assertThat(provider.calls).hasValue(submitted);
                provider.statusCode.set(410);
                error(gateway.get(nextPath, peer), 404, "video_not_found");
                provider.statusCode.set(200);
                provider.mediaType.set("text/html");
                error(gateway.get(nextPath, peer), 502, null);
                provider.mediaType.set("application/json");
                provider.taskStatus.set("SUCCESS");
                assertThat(body(gateway.get(nextPath, peer), 200).path("status").stringValue(null))
                        .isEqualTo("completed");
                error(gateway.get(nextPath + "/content", peer), 502, null);
                int beforeRotation = provider.calls.get();
                registry.updateProvider(target, true, "rotated-test-secret");
                error(gateway.get(nextPath, peer), 409, "video_provider_changed");
                assertThat(provider.calls).hasValue(beforeRotation);
            }
        }
    }

    @Test
    @Timeout(15)
    void validatesAndStreamsTheVideoAssetThroughTheBoundedTransport() throws Exception {
        try (var asset = new Provider();
                var transport = new ApacheLlmTransport(2, TIMEOUT);
                var streams = new OpenAiStreams(transport, TIMEOUT, LIMIT, METRICS)) {
            var router = new Router();
            router.get("/asset", request -> {
                var outgoing = new ApacheLlmTransport.Request(
                        URI.create(asset.endpoint() + "/asset.mp4"),
                        Map.of("Accept", "video/mp4"),
                        new byte[0],
                        null,
                        "GET");
                try {
                    return streams.openVideo(
                            outgoing, request.requestAborted(), System.nanoTime() + TIMEOUT.toNanos(), 32);
                } catch (OpenAiApi.Failure rejected) {
                    return OpenAiApi.json(rejected.status, JSON.createObjectNode());
                }
            });
            try (var gateway = new NettyHttp1TestServer(router)) {
                var response = gateway.get("/asset", null);
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(response.headers().firstValue("content-type")).contains("video/mp4");
                assertThat(response.body()).isEqualTo("fixture-video");
                asset.assetMode.set(404);
                assertThat(gateway.get("/asset", null).statusCode()).isEqualTo(404);
                asset.assetMode.set(413);
                assertThat(gateway.get("/asset", null).statusCode()).isEqualTo(502);
                asset.assetMode.set(302);
                int beforeRedirect = asset.calls.get();
                assertThat(gateway.get("/asset", null).statusCode()).isEqualTo(502);
                assertThat(asset.calls).hasValue(beforeRedirect + 1);
            }
        }
    }

    private static void persistExpired(
            LlmJobStore jobs, LlmRegistry.Model model, String team, LlmRegistry.Provider provider) throws Exception {
        String handle = "video_00000000000000000000000000000000";
        var snapshot = JSON.createObjectNode().put("id", handle).put("expires_at", 1);
        jobs.insert(new LlmJobStore.Entry(
                handle,
                "video",
                team,
                id(),
                model.name(),
                model.id(),
                provider.id(),
                provider.version(),
                MODEL,
                "old-provider-id",
                Map.of(),
                0,
                0,
                new LlmJobStore.Snapshot(snapshot.toString(), "completed", true, null, null, null, null)));
    }

    private static HikariDataSource database() {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setMaximumPoolSize(4);
        return new HikariDataSource(config);
    }

    private static SecretCipher cipher() {
        return SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
    }

    private static String issue(JdbcLlmRegistry registry, String user, String team, Set<String> models)
            throws Exception {
        long now = Instant.now().getEpochSecond();
        var record =
                new ApiTokenRecord(id(), user, id(), Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
        registry.issue(record, models);
        return JWT.issueApiToken(record);
    }

    private static JsonNode body(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return JSON.readTree(response.body());
    }

    private static void error(HttpResponse<String> response, int status, String code) {
        var body = body(response, status);
        if (code != null)
            assertThat(body.path("error").path("code").stringValue(null)).isEqualTo(code);
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private static final class Provider implements AutoCloseable {
        private final HttpServer server;
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger statusCode = new AtomicInteger(200);
        final AtomicInteger assetMode = new AtomicInteger(200);
        final AtomicReference<String> taskStatus = new AtomicReference<>("PROCESSING");
        final AtomicReference<String> mediaType = new AtomicReference<>("application/json");
        final AtomicReference<String> nextId = new AtomicReference<>(NATIVE_ID);
        final AtomicReference<ObjectNode> submission = new AtomicReference<>();

        Provider() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/paas/v4", this::api);
            server.start();
        }

        String endpoint() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/api/paas/v4";
        }

        private void api(HttpExchange exchange) throws IOException {
            try (exchange) {
                calls.incrementAndGet();
                String path = exchange.getRequestURI().getPath();
                if (path.endsWith("/asset.mp4")) {
                    if (exchange.getRequestHeaders().containsKey("Authorization")
                            || !List.of("video/mp4")
                                    .equals(exchange.getRequestHeaders().get("Accept"))) {
                        reply(exchange, 403, "text/plain", "forbidden");
                    } else {
                        asset(exchange);
                    }
                    return;
                }
                if (!List.of("Bearer " + SECRET)
                                .equals(exchange.getRequestHeaders().get("Authorization"))
                        || exchange.getRequestHeaders().containsKey("X-Caller-Private")) {
                    reply(exchange, 403, "text/plain", "forbidden");
                    return;
                }
                if ("POST".equals(exchange.getRequestMethod()) && path.endsWith("/videos/generations")) {
                    submission.set((ObjectNode) JSON.readTree(exchange.getRequestBody()));
                    var wire = observation().put("id", nextId.get());
                    reply(exchange, 201, "application/json", wire.toString());
                } else if ("GET".equals(exchange.getRequestMethod())
                        && path.endsWith("/async-result/" + nextId.get())) {
                    reply(
                            exchange,
                            statusCode.get(),
                            mediaType.get(),
                            observation().toString());
                } else {
                    reply(exchange, 404, "application/json", "{}");
                }
            }
        }

        private ObjectNode observation() {
            var request = submission.get();
            var result = JSON.createObjectNode().put("model", MODEL).put("task_status", taskStatus.get());
            result.set("request_id", request.path("request_id"));
            if ("SUCCESS".equals(taskStatus.get()))
                result.putArray("video_result").addObject().put("url", endpoint() + "/asset.mp4");
            return result;
        }

        private void asset(HttpExchange exchange) throws IOException {
            int mode = assetMode.get();
            switch (mode) {
                case 404 -> reply(exchange, 404, "text/plain", "missing");
                case 413 -> reply(exchange, 200, "video/mp4", "x".repeat(33));
                case 302 -> {
                    exchange.getResponseHeaders().set("Location", endpoint() + "/asset.mp4");
                    exchange.sendResponseHeaders(302, -1);
                }
                default -> {
                    exchange.getResponseHeaders().set("Content-Type", "video/mp4");
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().write("fixture-video".getBytes(StandardCharsets.US_ASCII));
                }
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }

        private static void reply(HttpExchange exchange, int status, String media, String body) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", media);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
