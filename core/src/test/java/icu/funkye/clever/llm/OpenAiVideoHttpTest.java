package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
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
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Isolated("Uses a loopback TLS certificate for the Apache transport")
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
            var events = new java.util.concurrent.CopyOnWriteArrayList<LlmChatGuardrails.Event>();
            new OpenAiApi(
                            new LlmCallerAccess(auth, registry, policy),
                            adapter,
                            LIMIT,
                            LIMIT,
                            null,
                            tracer,
                            videoPolicy(model.id(), events))
                    .register(router, null, jobStore, policy);
            try (var gateway = new NettyHttp1TestServer(router)) {
                error(gateway.post(VIDEOS, null, REQUEST), 401, null);
                error(gateway.post(VIDEOS + "?unexpected=1", submitter, REQUEST), 400, null);
                error(gateway.post(VIDEOS, submitter, REQUEST.replace("\"video\"", "\"chat\"")), 400, null);
                error(gateway.post(VIDEOS, restricted, REQUEST), 403, null);
                String blocked = REQUEST.replace("一朵花绽放", "a sensitive sc\\u0065ne");
                error(gateway.post(VIDEOS, restricted, blocked), 403, "model_access_denied");
                error(gateway.post(VIDEOS, submitter, blocked.replace("1280x720", "invalid")), 400, null);
                assertThat(events).isEmpty();
                var denied = gateway.post(VIDEOS, submitter, blocked);
                error(denied, 422, "guardrail_blocked");
                assertThat(denied.body()).doesNotContain("sensitive", "private-screen", SECRET, "video-provider");
                var multipart = "--part\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\nvideo\r\n"
                        + "--part\r\nContent-Disposition: form-data; name=\"prompt\"\r\n\r\nhide-this\r\n--part--\r\n";
                var unmaskable = gateway.postBytes(
                        VIDEOS,
                        submitter,
                        "multipart/form-data; boundary=part",
                        multipart.getBytes(StandardCharsets.UTF_8),
                        HttpResponse.BodyHandlers.ofString());
                error(unmaskable, 422, "guardrail_blocked");
                assertThat(unmaskable.body()).doesNotContain("hide-this", "private-screen", SECRET);
                assertThat(events)
                        .containsExactly(
                                guardEvent(LlmChatGuardrails.Mode.ENFORCE), guardEvent(LlmChatGuardrails.Mode.ENFORCE));
                assertThat(new JdbcLlmUsageStore(db)
                                .aggregate(owner, null, model.id())
                                .attempts())
                        .isZero();
                try (var connection = db.getConnection();
                        var query =
                                connection.prepareStatement("SELECT count(*) FROM clever_llm_job WHERE kind='video'");
                        var rows = query.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong(1)).isZero();
                }
                assertThat(provider.calls).hasValue(0);

                var created = gateway.post(
                        VIDEOS, submitter, REQUEST, Map.of("x-caller-private", List.of("not-provider-credential")));
                String publicId = body(created, 200).path("id").stringValue(null);
                assertThat(body(created, 200).path("model").stringValue(null)).isEqualTo("video");
                assertThat(events).hasSize(3).endsWith(guardEvent(LlmChatGuardrails.Mode.MONITOR));
                assertThat(OpenAiVideoWire.publicId(publicId)).isTrue();
                assertThat(created.body()).doesNotContain(NATIVE_ID, SECRET, "一朵花绽放");
                assertThat(recorded.get().attributes())
                        .containsEntry("gen_ai.provider.name", "zhipuai")
                        .containsEntry("clever.llm.model.alias", "video")
                        .containsEntry("gen_ai.request.model", MODEL)
                        .containsEntry("gen_ai.operation.name", "video")
                        .containsEntry("clever.llm.outcome", "success");
                assertThat(body(created, 200).path("status").stringValue(null)).isEqualTo("in_progress");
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
                assertThat(events).hasSize(3);
                provider.taskStatus.set("SUCCESS");
                provider.error.set("private-poll");
                int polls = provider.calls.get();
                var contradictory = gateway.get(path, peer);
                error(contradictory, 502, "upstream_error");
                assertThat(contradictory.body()).doesNotContain("private-poll", "asset.mp4");
                assertThat(provider.calls).hasValue(polls + 1);
                assertThat(jobStore.findBound(owner, "video", publicId)
                                .orElseThrow()
                                .snapshot()
                                .terminal())
                        .isFalse();
                provider.error.set(null);
                provider.taskStatus.set("PROCESSING");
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

                provider.taskStatus.set("PROCESSING");
                provider.nextId.set("rejected-native-id");
                provider.error.set("private-submit");
                var refused = gateway.post(VIDEOS, submitter, REQUEST);
                error(refused, 502, "upstream_error");
                assertThat(refused.body()).doesNotContain("private-submit", "rejected-native-id");
                assertThat(provider.calls).hasValue(idle + 2);
                String refusedId =
                        "video_" + provider.submission.get().path("request_id").stringValue(null);
                assertThat(OpenAiVideoWire.publicId(refusedId)).isTrue();
                assertThat(jobStore.findBound(owner, "video", refusedId)).isEmpty();
                assertThat(new JdbcLlmUsageStore(db)
                                .diagnostics(
                                        owner,
                                        refused.headers()
                                                .firstValue("x-clever-request-id")
                                                .orElseThrow()))
                        .extracting(LlmUsageStore.Attempt::outcome)
                        .containsExactly(PlatformRuntimeMetrics.LlmStreamOutcome.UPSTREAM_ERROR.name());
                provider.error.set(null);

                var quotas = new JdbcLlmQuotaStore(db);
                quotas.replace(
                        owner,
                        LlmQuotaStore.Scope.MODEL,
                        model.id(),
                        0,
                        new LlmQuotaStore.Limits(1L, null, null, null));
                provider.nextId.set("next-provider-id");
                provider.taskStatus.set("PROCESSING");
                awaitQuotaWindow();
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

    @ParameterizedTest
    @CsvSource({
        "alibaba, default",
        "volcengine, default",
        "runwayml, default",
        "alibaba, redirect",
        "volcengine, redirect",
        "runwayml, redirect",
        "zhipuai, default",
        "zhipuai, redirect",
        "runwayml, unconfirmed",
        "runwayml, timeout",
        "alibaba, different-port",
        "volcengine, missing-trust"
    })
    @Timeout(30)
    void submitsPollsAndDownloadsNativeVideoWithTheOriginalGrant(String wire, String delivery) throws Exception {
        var previousTls = SSLContext.getDefault();
        try (var asset = new SignedAsset();
                var provider = new NativeProvider(wire, asset.url(), delivery);
                var db = database()) {
            SSLContext.setDefault(asset.clientTls);
            try (var transport = new ApacheLlmTransport(2, TIMEOUT);
                    var streams = new OpenAiStreams(transport, TIMEOUT, LIMIT, METRICS)) {
                new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
                var identities = new JdbcIdentityStore(db);
                identities.ensureBuiltInRoles();
                var user = identities.createUser("native-video-owner", null, null, "hash", false, List.of());
                String team = identities
                        .createTeam("native-video-team", "", user.id(), List.of())
                        .id();
                String foreign = identities
                        .createTeam("native-video-foreign", "", user.id(), List.of())
                        .id();
                var registry = new JdbcLlmRegistry(db, cipher());
                var target = new LlmRegistry.Provider(id(), team, "native", provider.base(), wire, true, true, 0);
                registry.createProvider(target, SECRET);
                var model = new LlmRegistry.Model(
                        id(), team, "video", target.id(), provider.model(), true, 0, LlmRegistry.Capability.VIDEO);
                registry.createModel(model);
                new JdbcLlmQuotaStore(db)
                        .replace(
                                team,
                                LlmQuotaStore.Scope.MODEL,
                                model.id(),
                                0,
                                new LlmQuotaStore.Limits(1L, null, null, null));
                String caller = issue(registry, user.id(), team, Set.of(model.id()));
                var otherModel = new LlmRegistry.Model(
                        id(), team, "other", target.id(), provider.model(), true, 0, LlmRegistry.Capability.VIDEO);
                registry.createModel(otherModel);
                String restricted = issue(registry, user.id(), team, Set.of(otherModel.id()));
                String foreignCaller = issue(registry, user.id(), foreign, Set.of());
                var auth = new AuthService(
                        CleverConfig.fromSystem(),
                        JWT,
                        new JdbcApiTokenStore(db),
                        identities,
                        new SessionTokenService(new JdbcSessionTokenStore(db)));
                var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
                var callers = new LlmCallerAccess(auth, registry, policy);
                var jobStore = new JdbcLlmJobStore(db);
                var usage = new JdbcLlmUsageStore(db);
                var settings = new java.util.HashMap<String, String>();
                if (!delivery.equals("missing-trust")) settings.put("CLEVER_LLM_VIDEO_ASSET_ORIGINS", asset.origin());
                if (!delivery.equals("default"))
                    settings.put(
                            "CLEVER_LLM_VIDEO_REDIRECT_ORIGINS",
                            delivery.equals("different-port") ? "https://127.0.0.1:1" : asset.origin());
                var video = new OpenAiVideoJobs(
                        callers,
                        jobStore,
                        transport,
                        streams,
                        TIMEOUT,
                        LIMIT,
                        LIMIT,
                        usage,
                        METRICS,
                        policy,
                        TelemetryTracer.disabled(),
                        settings);
                var downloads = new Router();
                try (var adapter = new OpenAiChatAdapter(
                        transport,
                        delivery.equals("timeout") ? Duration.ofSeconds(1) : TIMEOUT,
                        LIMIT,
                        LIMIT,
                        METRICS,
                        usage)) {
                    var router = new Router();
                    var events = new java.util.concurrent.CopyOnWriteArrayList<LlmChatGuardrails.Event>();
                    var api = new OpenAiApi(
                            callers,
                            adapter,
                            LIMIT,
                            LIMIT,
                            null,
                            TelemetryTracer.disabled(),
                            videoPolicy(model.id(), events));
                    api.register(router, null, jobStore, policy);
                    api.registerVideo(downloads, video);
                    try (var gateway = new NettyHttp1TestServer(router);
                            var proxy = new NettyHttp1TestServer(downloads)) {
                        error(gateway.post(VIDEOS, caller, REQUEST.replace("1280x720", "123x456")), 400, null);
                        String blockedPrompt = REQUEST.replace("一朵花绽放", "sensitive scene");
                        error(gateway.post(VIDEOS, restricted, blockedPrompt), 403, "model_access_denied");
                        assertThat(events).isEmpty();
                        error(gateway.post(VIDEOS, caller, blockedPrompt), 422, "guardrail_blocked");
                        assertThat(events).containsExactly(guardEvent(LlmChatGuardrails.Mode.ENFORCE));
                        assertThat(usage.aggregate(team, null, model.id()).attempts())
                                .isZero();
                        assertThat(provider.calls).hasValue(0);
                        awaitQuotaWindow();
                        var createdResponse =
                                gateway.post(VIDEOS, caller, REQUEST, Map.of("x-caller-private", List.of("private")));
                        provider.releaseReply.countDown();
                        if (delivery.equals("unconfirmed") || delivery.equals("timeout")) {
                            boolean timeout = delivery.equals("timeout");
                            error(
                                    createdResponse,
                                    timeout ? 504 : 502,
                                    timeout ? "upstream_timeout" : "upstream_error");
                            assertThat(createdResponse.body())
                                    .doesNotContain(NATIVE_ID, SECRET, "一朵花绽放", "private-reply", "total_tokens");
                            // Dispatch occurred. Never retry or refund the accepted request when the outcome is
                            // unknown.
                            error(gateway.post(VIDEOS, caller, REQUEST), 429, "quota_exceeded");
                            assertThat(provider.calls).hasValue(1);
                            assertThat(provider.submissions).hasValue(1);
                            assertThat(provider.submission.get().path("model").textValue())
                                    .isEqualTo("gen4.5");
                            assertThat(asset.calls).hasValue(0);
                            var receipt = createdResponse
                                    .headers()
                                    .firstValue("x-clever-request-id")
                                    .orElseThrow();
                            assertThat(usage.diagnostics(team, receipt))
                                    .singleElement()
                                    .satisfies(attempt -> {
                                        assertThat(attempt.operation()).isEqualTo("VIDEO");
                                        assertThat(attempt.outcome()).isEqualTo(timeout ? "TIMEOUT" : "UPSTREAM_ERROR");
                                        assertThat(attempt.inputTokens()).isNull();
                                        assertThat(attempt.outputTokens()).isNull();
                                        assertThat(attempt.totalTokens()).isNull();
                                    });
                            var settled = usage.aggregate(team, null, model.id());
                            assertThat(settled.requests()).isOne();
                            assertThat(settled.attempts()).isOne();
                            assertThat(settled.pending()).isZero();
                            assertThat(settled.succeeded()).isZero();
                            assertThat(settled.reported()).isZero();
                            assertThat(settled.timedOut()).isEqualTo(timeout ? 1L : 0L);
                            assertThat(settled.upstreamErrors()).isEqualTo(timeout ? 0L : 1L);
                            assertThat(settled.total()).isNull();
                            return;
                        }
                        var created = body(createdResponse, 200);
                        assertThat(created.path("model").stringValue(null)).isEqualTo("video");
                        assertThat(events).hasSize(2).endsWith(guardEvent(LlmChatGuardrails.Mode.MONITOR));
                        assertThat(created.path("status").stringValue(null))
                                .isEqualTo(provider.zhipu ? "in_progress" : "queued");
                        assertThat(createdResponse.body()).doesNotContain(NATIVE_ID, SECRET, "一朵花绽放");
                        assertThat(provider.submissions).hasValue(1);
                        assertThat(provider.submission.get())
                                .isEqualTo(provider.expected(created.path("id").textValue()));
                        error(gateway.post(VIDEOS, caller, REQUEST), 429, "quota_exceeded");
                        int checks = events.size();
                        String path = VIDEOS + "/" + created.path("id").stringValue(null);
                        error(gateway.get(path, foreignCaller), 404, "video_not_found");
                        assertThat(provider.calls).hasValue(1);
                        if (RunwayVideoWire.ADAPTER.equals(wire)) {
                            provider.runwayState.set("THROTTLED");
                            assertThat(body(gateway.get(path, caller), 200)
                                            .path("status")
                                            .stringValue(null))
                                    .isEqualTo("queued");
                            provider.runwayState.set("unknown-private-state");
                            var unknown = gateway.get(path, caller);
                            error(unknown, 502, "upstream_error");
                            assertThat(unknown.body()).doesNotContain("unknown-private-state", NATIVE_ID, SECRET);
                            // A failed poll leaves the existing charge and the nonterminal job unchanged.
                            var unchanged = usage.aggregate(team, null, model.id());
                            assertThat(unchanged.requests()).isOne();
                            assertThat(unchanged.attempts()).isOne();
                            assertThat(unchanged.succeeded()).isOne();
                            assertThat(unchanged.upstreamErrors()).isZero();
                            assertThat(unchanged.reported()).isZero();
                            assertThat(unchanged.total()).isNull();
                            assertThat(provider.submissions).hasValue(1);
                            assertThat(asset.calls).hasValue(0);
                            provider.runwayState.set("RUNNING");
                        }
                        assertThat(body(gateway.get(path, caller), 200)
                                        .path("status")
                                        .stringValue(null))
                                .isEqualTo("in_progress");
                        assertThat(proxy.get(path + "/content", caller).statusCode())
                                .isEqualTo(409);
                        assertThat(asset.calls).hasValue(0);
                        provider.completed.set(true);
                        provider.pollId.set("mismatched-native-id");
                        error(gateway.get(path, caller), 502, null);
                        provider.pollId.set(NATIVE_ID);
                        provider.resultUrl.set(null);
                        // Zhipu requires the asset only for a download. Its status response may omit the URL.
                        if (provider.zhipu) error(proxy.get(path + "/content", caller), 502, "upstream_error");
                        else error(gateway.get(path, caller), 502, null);
                        assertThat(asset.calls).hasValue(0);
                        provider.resultUrl.set(asset.url());
                        var complete = gateway.get(path, caller);
                        assertThat(body(complete, 200).path("model").stringValue(null))
                                .isEqualTo("video");
                        assertThat(body(complete, 200).path("status").stringValue(null))
                                .isEqualTo("completed");
                        assertThat(complete.body()).doesNotContain("signed-fixture", "/result.mp4", NATIVE_ID);
                        int completedCalls = provider.calls.get();
                        error(proxy.get(path + "/content", foreignCaller), 404, "video_not_found");
                        error(proxy.get(path + "/content", restricted), 403, "model_access_denied");
                        error(proxy.get(path + "/content?redirect=true", caller), 400, null);
                        assertThat(provider.calls).hasValue(completedCalls);
                        assertThat(events).hasSize(checks);
                        assertThat(usage.aggregate(team, null, model.id()).attempts())
                                .isOne();
                        assertThat(usage.diagnostics(
                                        team,
                                        createdResponse
                                                .headers()
                                                .firstValue("x-clever-request-id")
                                                .orElseThrow()))
                                .extracting(LlmUsageStore.Attempt::operation)
                                .containsExactly("VIDEO");
                        var content = proxy.get(
                                path + "/content?variant=video",
                                caller,
                                Map.of("x-caller-private", List.of("private")));
                        assertThat(provider.calls).hasValue(completedCalls + 1);
                        if (delivery.equals("missing-trust")) {
                            error(content, 502, "upstream_error");
                            assertThat(content.headers().allValues("location")).isEmpty();
                            assertThat(content.body()).doesNotContain("signed-fixture");
                            assertThat(asset.calls).hasValue(0);
                            return;
                        }
                        if (delivery.equals("redirect")) {
                            assertThat(content.statusCode()).as(content.body()).isEqualTo(302);
                            assertThat(content.headers().allValues("location")).containsExactly(asset.url());
                            assertThat(content.headers().allValues("cache-control"))
                                    .containsExactly("no-store");
                            assertThat(content.headers().allValues("pragma")).containsExactly("no-cache");
                            assertThat(content.headers().allValues("referrer-policy"))
                                    .containsExactly("no-referrer");
                            assertThat(content.body()).isEmpty();
                            assertThat(content.headers().toString()).doesNotContain(caller, SECRET, "x-caller-private");
                            assertThat(asset.calls).hasValue(0);
                            for (String bad : List.of(
                                    asset.url().replace("https:", "http:"),
                                    asset.url().replace("https://", "https://private@"),
                                    asset.url().replace("127.0.0.1", "127.0.0.2"),
                                    asset.url() + "#private",
                                    asset.url() + "&token=" + SECRET,
                                    asset.url() + "&token=" + SECRET.replace("-", "%2D"),
                                    asset.url() + "&header=%0d%0aBad")) {
                                provider.resultUrl.set(bad);
                                var denied = proxy.get(path + "/content", caller);
                                error(denied, 502, "upstream_error");
                                assertThat(denied.headers().allValues("location"))
                                        .isEmpty();
                                assertThat(denied.body()).doesNotContain(SECRET, "signed-fixture", "private");
                            }
                            provider.resultUrl.set(asset.url());
                            provider.beforePollReply.set(() -> {
                                // Simulate a legacy writer that rotated the credential without increasing the version.
                                replaceSecret(db, target.id(), "unversioned-key");
                                return null;
                            });
                            var changed = proxy.get(path + "/content", caller);
                            error(changed, 409, "video_provider_changed");
                            assertThat(changed.headers().allValues("location")).isEmpty();
                            replaceSecret(db, target.id(), SECRET);
                            provider.beforePollReply.set(() -> {
                                registry.updateProvider(target, true, "rotated-secret");
                                return null;
                            });
                            var stale = proxy.get(path + "/content", caller);
                            error(stale, 403, "model_access_denied");
                            assertThat(stale.headers().allValues("location")).isEmpty();
                            int rotatedCalls = provider.calls.get();
                            error(proxy.get(path + "/content", caller), 409, "video_provider_changed");
                            assertThat(provider.calls).hasValue(rotatedCalls);
                            assertThat(asset.calls).hasValue(0);
                            assertThat(events).hasSize(checks);
                            assertThat(usage.aggregate(team, null, model.id()).attempts())
                                    .isOne();
                            return;
                        }
                        assertThat(content.statusCode()).isEqualTo(200);
                        assertThat(content.headers().allValues("location")).isEmpty();
                        assertThat(content.body()).isEqualTo("fixture-mp4");
                        assertThat(content.headers().firstValue("content-type")).contains("video/mp4");
                        assertThat(asset.calls).hasValue(1);
                        provider.resultUrl.set(asset.url().replace("https:", "http:"));
                        assertThat(proxy.get(path + "/content", caller).statusCode())
                                .isEqualTo(502);
                        assertThat(asset.calls).hasValue(1);
                        provider.resultUrl.set(asset.url());
                        asset.redirect.set(true);
                        assertThat(proxy.get(path + "/content", caller).statusCode())
                                .isEqualTo(502);
                        assertThat(asset.calls).hasValue(2);
                        registry.updateProvider(target, true, "rotated-secret");
                        error(gateway.get(path, caller), 409, "video_provider_changed");
                        assertThat(events).hasSize(checks);
                        assertThat(usage.aggregate(team, null, model.id()).attempts())
                                .isOne();
                    }
                }
            }
        } finally {
            SSLContext.setDefault(previousTls);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"zhipuai", "runwayml", "alibaba", "volcengine"})
    void rejectsContradictoryVideoErrorsOnSubmitAndPoll(String adapter) {
        String publicId = "video_0123456789abcdef0123456789abcdef";
        var prior = JSON.createObjectNode().put("id", publicId).put("status", "queued");
        var remote = JSON.createObjectNode()
                .put("id", NATIVE_ID)
                .put("model", MODEL)
                .put("request_id", OpenAiVideoWire.requestId(publicId))
                .put("task_status", "PROCESSING")
                .put("status", adapter.equals("runwayml") ? "RUNNING" : "running");
        remote.putObject("output").put("task_id", NATIVE_ID).put("task_status", "RUNNING");
        for (boolean create : List.of(true, false)) {
            var project = (java.util.function.Supplier<ObjectNode>) () -> switch (adapter) {
                case RunwayVideoWire.ADAPTER -> RunwayVideoWire.project(remote, prior, NATIVE_ID, create);
                case WanVideoWire.ADAPTER -> WanVideoWire.project(remote, prior, NATIVE_ID);
                case SeedanceVideoWire.ADAPTER -> SeedanceVideoWire.project(remote, prior, NATIVE_ID, create);
                default -> OpenAiVideoWire.project(remote, prior, MODEL, NATIVE_ID);
            };
            remote.putNull("error");
            boolean queued =
                    create && (adapter.equals(RunwayVideoWire.ADAPTER) || adapter.equals(SeedanceVideoWire.ADAPTER));
            assertThat(project.get().path("status").stringValue(null)).isEqualTo(queued ? "queued" : "in_progress");
            remote.putObject("error").put("message", "private-upstream-error");
            assertThatThrownBy(project::get).isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> {
                assertThat(failure.status).isEqualTo(502);
                assertThat(failure.getMessage()).doesNotContain("private-upstream-error");
            });
        }
    }

    @Test
    void mapsDocumentedNativeVideoFailuresWithoutReturningProviderErrors() {
        var prior = JSON.createObjectNode().put("id", id()).put("status", "queued");
        for (String status : List.of("FAILED", "CANCELED", "UNKNOWN")) {
            var response = JSON.createObjectNode();
            response.putObject("output")
                    .put("task_id", NATIVE_ID)
                    .put("task_status", status)
                    .put("code", "InvalidParameter")
                    .put("message", "private upstream exception");
            var result = WanVideoWire.project(response, prior, NATIVE_ID);
            assertThat(result.path("status").stringValue(null)).isEqualTo("failed");
            assertThat(result.toString()).doesNotContain("private upstream", "InvalidParameter", NATIVE_ID);
        }
        for (String status : List.of("failed", "cancelled", "expired")) {
            var response = JSON.createObjectNode().put("id", NATIVE_ID).put("status", status);
            response.putObject("error").put("code", "InvalidParameter").put("message", "private upstream exception");
            var result = SeedanceVideoWire.project(response, prior, NATIVE_ID, false);
            assertThat(result.path("status").stringValue(null)).isEqualTo("failed");
            assertThat(result.toString()).doesNotContain("private upstream", "InvalidParameter", NATIVE_ID);
        }
    }

    @Test
    void usesDocumentedWanAndSeedancePixelDimensionsAndPerModelLimits() {
        var input = new OpenAiVideoWire.Submit("video", "prompt", 12, "1104x832");
        String wanModel = "wan2.7-t2v";
        var wan = WanVideoWire.submit(
                URI.create("https://dashscope.aliyuncs.com/api/v1"),
                SECRET,
                wanModel,
                WanVideoWire.normalize(input, wanModel));
        assertThat(wan.target().toString())
                .isEqualTo("https://dashscope.aliyuncs.com/api/v1/services/aigc/video-generation/video-synthesis");
        assertThat(JSON.readTree(wan.body()).path("parameters"))
                .isEqualTo(JSON.readTree("{\"duration\":12,\"resolution\":\"720P\",\"ratio\":\"4:3\"}"));
        assertThatThrownBy(() -> WanVideoWire.normalize(input, "wan2.2-t2v-plus"))
                .isInstanceOf(OpenAiApi.Failure.class);
        var allowedWan = OpenAiVideoWire.assetUri(
                "https://dashscope-result-bj.oss-accelerate.aliyuncs.com/a.mp4?signature=example",
                WanVideoWire.origins(null));
        assertThat(allowedWan.getRawQuery()).isEqualTo("signature=example");
        assertThatThrownBy(() -> OpenAiVideoWire.assetUri(
                        "https://bucket.oss-accelerate.aliyuncs.com/a.mp4", WanVideoWire.origins(null)))
                .isInstanceOf(OpenAiApi.Failure.class);

        String seedanceModel = "doubao-seedance-2-5-260628";
        var seedanceInput = new OpenAiVideoWire.Submit("video", "prompt", 25, "3840x2160");
        var seedance = SeedanceVideoWire.submit(
                URI.create("https://ark.cn-beijing.volces.com"),
                SECRET,
                seedanceModel,
                SeedanceVideoWire.normalize(seedanceInput, seedanceModel));
        assertThat(seedance.target().toString())
                .isEqualTo("https://ark.cn-beijing.volces.com/api/v3/contents/generations/tasks");
        assertThat(JSON.readTree(seedance.body()).path("resolution").stringValue(null))
                .isEqualTo("4k");
        assertThatThrownBy(() -> SeedanceVideoWire.normalize(
                        new OpenAiVideoWire.Submit("video", "prompt", 10, "3840x2160"),
                        "doubao-seedance-2-5-flash-261115"))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    private static void awaitQuotaWindow() throws InterruptedException {
        // Embedded H2 uses this JVM's wall clock. Both submissions must land in the same RPM bucket.
        long remaining = 60_000 - Math.floorMod(System.currentTimeMillis(), 60_000L);
        if (remaining <= TIMEOUT.toMillis()) Thread.sleep(remaining + 1);
    }

    private static LlmChatGuardrails.Event guardEvent(LlmChatGuardrails.Mode mode) {
        return new LlmChatGuardrails.Event(LlmChatGuardrails.Direction.INPUT, mode, LlmChatGuardrails.Outcome.BLOCK);
    }

    private static LlmChatGuardrails videoPolicy(String registration, List<LlmChatGuardrails.Event> events) {
        var bindings = LlmGuardrailBindings.parse(
                """
                {"definitions":[
                   {"id":"private-screen","local":{"mode":"enforce","rules":[
                       {"direction":"input","action":"block","literal":"sensitive scene"},
                       {"direction":"input","action":"redact","literal":"hide-this"},
                       {"direction":"input","action":"block","literal":"video"},
                       {"direction":"input","action":"block","literal":"1280x720"}]}},
                   {"id":"watch","local":{"mode":"monitor","rules":[
                       {"direction":"input","action":"block","literal":"一朵花"}]}},
                   {"id":"other","local":{"mode":"enforce","rules":[
                       {"direction":"input","action":"block","literal":"一朵花"}]}}],
                 "bindings":[
                   {"guardrail_id":"private-screen","surface":"video","scope":"model","scope_id":"%s"},
                   {"guardrail_id":"watch","surface":"video","scope":"deployment"},
                   {"guardrail_id":"other","surface":"video","scope":"model","scope_id":"video"},
                   {"guardrail_id":"other","scope":"deployment"}]}
                """
                        .formatted(registration));
        return new LlmChatGuardrails(null, events::add, bindings);
    }

    private static void replaceSecret(HikariDataSource db, String provider, String secret) throws Exception {
        try (var connection = db.getConnection();
                var update = connection.prepareStatement("UPDATE clever_llm_provider SET secret_enc=? WHERE id=?")) {
            update.setString(1, cipher().encrypt(secret));
            update.setString(2, provider);
            assertThat(update.executeUpdate()).isOne();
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

    static final class NativeProvider implements AutoCloseable {
        private final boolean wan;
        private final boolean runway;
        private final boolean zhipu;
        private final String delivery;
        private final CountDownLatch releaseReply = new CountDownLatch(1);
        private final AtomicReference<String> runwayState = new AtomicReference<>("RUNNING");
        private final HttpServer server;
        final AtomicInteger calls = new AtomicInteger();
        private final AtomicInteger submissions = new AtomicInteger();
        private final AtomicReference<JsonNode> submission = new AtomicReference<>();
        private final AtomicReference<String> pollId = new AtomicReference<>(NATIVE_ID);
        private final AtomicReference<String> resultUrl;
        private final AtomicReference<java.util.concurrent.Callable<Void>> beforePollReply = new AtomicReference<>();
        private final java.util.concurrent.atomic.AtomicBoolean completed =
                new java.util.concurrent.atomic.AtomicBoolean();

        NativeProvider(String wire, String assetUrl) throws IOException {
            this(wire, assetUrl, "default");
        }

        NativeProvider(String wire, String assetUrl, String delivery) throws IOException {
            this.delivery = delivery;
            zhipu = "zhipuai".equals(wire);
            wan = WanVideoWire.ADAPTER.equals(wire);
            runway = RunwayVideoWire.ADAPTER.equals(wire);
            resultUrl = new AtomicReference<>(assetUrl);
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.start();
        }

        private void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                calls.incrementAndGet();
                String path = exchange.getRequestURI().getPath();
                String submitPath = wan
                        ? "/api/v1/services/aigc/video-generation/video-synthesis"
                        : runway ? "/v1/text_to_video" : "/api/v3/contents/generations/tasks";
                String pollPrefix =
                        wan ? "/api/v1/tasks/" : runway ? "/v1/tasks/" : "/api/v3/contents/generations/tasks/";
                if (zhipu) {
                    submitPath = "/api/paas/v4/videos/generations";
                    pollPrefix = "/api/paas/v4/async-result/";
                }
                boolean post = path.equals(submitPath) && "POST".equals(exchange.getRequestMethod());
                boolean poll = path.equals(pollPrefix + NATIVE_ID) && "GET".equals(exchange.getRequestMethod());
                var headers = exchange.getRequestHeaders();
                if (!List.of("Bearer " + SECRET).equals(headers.get("Authorization"))
                        || headers.containsKey("X-Caller-Private")
                        || (runway
                                ? !List.of("2024-11-06").equals(headers.get("X-Runway-Version"))
                                : headers.containsKey("X-Runway-Version"))
                        || (wan && post
                                ? !List.of("enable").equals(headers.get("X-DashScope-Async"))
                                : headers.containsKey("X-DashScope-Async"))) {
                    Provider.reply(exchange, 403, "application/json", "{}");
                    return;
                }
                if (!post && !poll) {
                    Provider.reply(exchange, 404, "application/json", "{}");
                    return;
                }
                if (post) {
                    submissions.incrementAndGet();
                    submission.set(JSON.readTree(exchange.getRequestBody()));
                    if (delivery.equals("timeout")) {
                        try {
                            if (!releaseReply.await(8, TimeUnit.SECONDS))
                                throw new IOException("Timed out waiting for the caller to finish");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IOException(interrupted);
                        }
                        return;
                    }
                    if (delivery.equals("unconfirmed")) {
                        var rejected = JSON.createObjectNode().put("id", NATIVE_ID);
                        rejected.putObject("error").put("message", "private-reply");
                        rejected.putObject("usage").put("total_tokens", 999);
                        Provider.reply(exchange, 200, "application/json", rejected.toString());
                        return;
                    }
                }
                var response = JSON.createObjectNode();
                if (zhipu) {
                    response.put("id", post ? NATIVE_ID : pollId.get())
                            .put("model", model())
                            .put("task_status", !post && completed.get() ? "SUCCESS" : "PROCESSING");
                    response.set("request_id", submission.get().path("request_id"));
                    if (!post && completed.get())
                        response.putArray("video_result").addObject().put("url", resultUrl.get());
                } else if (wan) {
                    var output = response.putObject("output")
                            .put("task_id", post ? NATIVE_ID : pollId.get())
                            .put("task_status", post ? "PENDING" : completed.get() ? "SUCCEEDED" : "RUNNING");
                    if (!post && completed.get()) output.put("video_url", resultUrl.get());
                } else if (runway) {
                    response.put("id", post ? NATIVE_ID : pollId.get());
                    if (!post) {
                        response.put("status", completed.get() ? "SUCCEEDED" : runwayState.get());
                        if (completed.get()) response.putArray("output").add(resultUrl.get());
                    }
                } else {
                    response.put("id", post ? NATIVE_ID : pollId.get());
                    if (!post) {
                        response.put("model", model()).put("status", completed.get() ? "succeeded" : "running");
                        if (completed.get()) response.putObject("content").put("video_url", resultUrl.get());
                    }
                }
                var callback = poll ? beforePollReply.getAndSet(null) : null;
                if (callback != null) {
                    try {
                        callback.call();
                    } catch (Exception failure) {
                        throw new IOException(failure);
                    }
                }
                Provider.reply(exchange, 200, "application/json", response.toString());
            }
        }

        String base() {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            if (zhipu) return base + "/api/paas/v4/";
            return base + (wan ? "/compatible-mode/v1/" : runway ? "/v1/" : "/api/v3/");
        }

        String model() {
            if (zhipu) return MODEL;
            return wan ? "wan2.6-t2v" : runway ? "gen4.5" : "doubao-seedance-2-0-260128";
        }

        private JsonNode expected(String publicId) {
            if (zhipu)
                return JSON.createObjectNode()
                        .put("model", MODEL)
                        .put("prompt", "一朵花绽放")
                        .put("duration", 5)
                        .put("size", "1280x720")
                        .put("request_id", OpenAiVideoWire.requestId(publicId));
            if (runway)
                return JSON.readTree(
                        """
                    {"model":"gen4.5","promptText":"一朵花绽放","duration":5,"ratio":"1280:720"}
                    """);
            return JSON.readTree(
                    wan
                            ? """
                    {"model":"wan2.6-t2v","input":{"prompt":"一朵花绽放"},
                     "parameters":{"duration":5,"size":"1280*720"}}
                    """
                            : """
                    {"model":"doubao-seedance-2-0-260128","duration":5,"resolution":"720p","ratio":"16:9",
                     "content":[{"type":"text","text":"一朵花绽放"}]}
                    """);
        }

        @Override
        public void close() {
            releaseReply.countDown();
            server.stop(0);
        }
    }

    private static final class SignedAsset implements AutoCloseable {
        private static final String FIXTURE = "/icu/funkye/clever/localcatalog/tls/loopback-";
        private final HttpsServer server;
        private final SSLContext clientTls;
        private final AtomicInteger calls = new AtomicInteger();
        private final java.util.concurrent.atomic.AtomicBoolean redirect =
                new java.util.concurrent.atomic.AtomicBoolean();

        private SignedAsset() throws Exception {
            Certificate certificate;
            try (var pem = getClass().getResourceAsStream(FIXTURE + "cert.pem")) {
                certificate = CertificateFactory.getInstance("X.509").generateCertificate(pem);
            }
            byte[] key;
            try (var pem = getClass().getResourceAsStream(FIXTURE + "key.pem")) {
                var text = new String(pem.readAllBytes(), StandardCharsets.US_ASCII)
                        .replace("-----BEGIN PRIVATE KEY-----", "")
                        .replace("-----END PRIVATE KEY-----", "");
                key = Base64.getMimeDecoder().decode(text);
            }
            var store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            char[] password = "test".toCharArray();
            store.setKeyEntry(
                    "id",
                    KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(key)),
                    password,
                    new Certificate[] {certificate});
            store.setCertificateEntry("asset", certificate);
            var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(store, password);
            var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(store);
            var serverTls = SSLContext.getInstance("TLS");
            serverTls.init(keys.getKeyManagers(), null, null);
            clientTls = SSLContext.getInstance("TLS");
            clientTls.init(null, trust.getTrustManagers(), null);
            server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setHttpsConfigurator(new HttpsConfigurator(serverTls));
            server.createContext("/", this::handle);
            server.start();
        }

        private void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                calls.incrementAndGet();
                var request = exchange.getRequestURI();
                var headers = exchange.getRequestHeaders();
                if (!"/result.mp4".equals(request.getPath())
                        || !"signature=signed-fixture".equals(request.getRawQuery())
                        || !List.of("video/mp4").equals(headers.get("Accept"))
                        || headers.containsKey("Authorization")
                        || headers.containsKey("Cookie")
                        || headers.containsKey("X-Caller-Private")
                        || headers.containsKey("X-DashScope-Async")) {
                    Provider.reply(exchange, 403, "text/plain", "forbidden");
                } else if (redirect.get()) {
                    exchange.getResponseHeaders().set("Location", origin() + "/redirect.mp4");
                    exchange.sendResponseHeaders(302, -1);
                } else {
                    Provider.reply(exchange, 200, "video/mp4", "fixture-mp4");
                }
            }
        }

        private String origin() {
            return "https://127.0.0.1:" + server.getAddress().getPort();
        }

        private String url() {
            return origin() + "/result.mp4?signature=signed-fixture";
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    static final class Provider implements AutoCloseable {
        private final HttpServer server;
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger statusCode = new AtomicInteger(200);
        final AtomicInteger assetMode = new AtomicInteger(200);
        final AtomicReference<String> taskStatus = new AtomicReference<>("PROCESSING");
        final AtomicReference<String> error = new AtomicReference<>();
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
            if (error.get() != null) result.putObject("error").put("message", error.get());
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
