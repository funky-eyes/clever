package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.RequestAbortSignal;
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
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmHeadroomHttpTest {
    private static final String CHAT = "/v1/chat/completions";
    private static final String SIDECAR_TOKEN = "test-sidecar-credential";
    private static final String OLD = "An old verbose note containing private-data and extra detail.";
    private static final String CHAT_BODY =
            """
            {"model":"chat","stream":%b,"temperature":0.4,"messages":[
              {"role":"system","content":"original instruction"},
              {"role":"user","content":"%s"},
              {"role":"assistant","content":"assistant reply","tool_calls":[
                {"id":"call_1","type":"function","function":{"name":"lookup","arguments":"{}"}}]},
              {"role":"tool","tool_call_id":"call_1","content":"latest tool result"},
              {"role":"user","content":"latest request"}
            ],"tools":[{"type":"function","function":{"name":"lookup","parameters":{"type":"object"}}}]}
            """;

    @Test
    @Timeout(30)
    void guardsAndProjectsOnlyEarlierTextForJsonAndSseAndFencesStalePolicies() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        var timeout = Duration.ofSeconds(5);
        try (var fixture = new Fixture();
                var db = new HikariDataSource(config);
                var transport = new ApacheLlmTransport(2, timeout)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identity = new JdbcIdentityStore(db);
            identity.ensureBuiltInRoles();
            var owner = identity.createUser("headroom-owner", null, null, "test-hash", true, List.of());
            var team =
                    identity.createTeam("headroom", "", owner.id(), List.of()).id();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            var replica = new JdbcLlmRegistry(db, cipher);
            var provider = new LlmRegistry.Provider(
                    UUID.randomUUID().toString(),
                    team,
                    "chat-upstream",
                    fixture.origin() + "/v1",
                    "openai",
                    true,
                    true,
                    0);
            registry.createProvider(provider, "test-provider-credential");
            var model = new LlmRegistry.Model(
                    UUID.randomUUID().toString(), team, "chat", provider.id(), "native-chat", true, 0);
            registry.createModel(model);
            var jwt = new LocalJwtService(Optional.of("only-a-test-headroom-signing-key-123"));
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
            var auth = new AuthService(CleverConfig.fromSystem(), jwt, new JdbcApiTokenStore(db), identity, sessions);
            var usage = new JdbcLlmUsageStore(db);
            long now = Instant.now().getEpochSecond();
            String admin = sessions.issue(jwt, owner.id(), null, owner.version(), now, now + 3600)
                    .token();
            var token = new ApiTokenRecord(
                    UUID.randomUUID().toString(),
                    owner.id(),
                    "headroom-caller",
                    Set.of("llm.invoke"),
                    Set.of(team),
                    false,
                    now,
                    now + 3600,
                    null);
            registry.issue(token, Set.of(model.id()));
            String bearer = jwt.issueApiToken(token);
            var target = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var router = new Router();
            var audit = new AuditTrailService(new JdbcAuditTrailStore(db), identity);
            new LlmManagementApi(auth, registry, target, audit).register(router, usage);
            String path = "/teams/" + team + "/llm/models/" + model.id() + "/chat-policy";
            try (var adapter =
                    new OpenAiChatAdapter(transport, timeout, 65536, 65536, PlatformRuntimeMetrics.disabled(), usage)) {
                new OpenAiApi(new LlmCallerAccess(auth, replica, target), adapter, 65536).register(router);
                LlmUrlRewrites.configure(router, LlmUrlRewritesTest.CHAT);
                try (var gateway = new NettyHttp1TestServer(router)) {
                    exercise(fixture, router, gateway, path, admin, bearer, registry, replica, usage, model);
                }
            }
        }
    }

    private static RequestAbortSignal disconnectSignal(CompletableFuture<Void> aborted) {
        return new RequestAbortSignal() {
            @Override
            public boolean isAborted() {
                return aborted.isDone();
            }

            @Override
            public CompletionStage<Void> whenAborted() {
                return aborted.minimalCompletionStage();
            }
        };
    }

    @Test
    void optInTurnLimitCountsUtf8BytesAndRetainsLegacyPolicies() throws Exception {
        try (var fixture = new Fixture();
                var transport = new ApacheLlmTransport(2, Duration.ofSeconds(5))) {
            var headroom = new LlmHeadroom(transport, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            var config = JSON.createObjectNode()
                    .put("api_base", fixture.origin() + "/headroom")
                    .put("timeout_ms", 5000);
            assertThat(LlmHeadroom.Config.parse(config).toJson().has("turn_id_utf8"))
                    .isFalse();
            assertThat(LlmHeadroom.Config.parse(config.put("turn_id_utf8", false))
                            .toJson()
                            .has("turn_id_utf8"))
                    .isFalse();
            for (String bad : List.of("null", "1", "\"true\"", "{}")) {
                config.set("turn_id_utf8", JSON.readTree(bad));
                assertThatThrownBy(() -> LlmHeadroom.Config.parse(config)).isInstanceOf(IllegalArgumentException.class);
            }
            var policy =
                    new LlmHeadroom.Policy(LlmHeadroom.Config.parse(config.put("turn_id_utf8", true)), SIDECAR_TOKEN);
            assertThat(policy.config().toJson().path("turn_id_utf8").booleanValue())
                    .isTrue();
            var original = OpenAiChatJson.request(bytes(CHAT_BODY.formatted(false, OLD)));
            for (String prefix : List.of("界".repeat(41), "🌐".repeat(30) + "界")) {
                for (int size : List.of(127, 128, 129)) {
                    String id = prefix + "x".repeat(size - 123);
                    assertThat(id.getBytes(StandardCharsets.UTF_8)).hasSize(size);
                    fixture.turnJson.set(JSON.writeValueAsString(id));
                    java.util.concurrent.Callable<LlmHeadroom.Prepared> prepare = () -> headroom.prepare(
                            original,
                            "native-chat",
                            LlmHeadroomTranscript.Wire.CHAT,
                            policy,
                            false,
                            false,
                            System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
                            RequestAbortSignal.NONE,
                            () -> {});
                    if (size <= 128) {
                        assertThat(prepare.call()
                                        .body()
                                        .at("/messages/1/content")
                                        .asText())
                                .isEqualTo("short note");
                    } else {
                        assertThatThrownBy(prepare::call).isInstanceOfSatisfying(OpenAiApi.Failure.class, e -> {
                            assertThat(e.status).isEqualTo(502);
                            assertThat(e.code).isEqualTo("headroom_error");
                            assertThat(e.getMessage()).doesNotContain(id, SIDECAR_TOKEN, OLD);
                        });
                    }
                }
            }
            assertThat(fixture.sidecarCalls).hasValue(6);
        }
    }

    @Test
    void compressionRequiresAValidUnicodeTurnIdWithinTheExistingLengthLimit() throws Exception {
        try (var fixture = new Fixture();
                var transport = new ApacheLlmTransport(2, Duration.ofSeconds(5))) {
            var headroom = new LlmHeadroom(transport, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            var policy = new LlmHeadroom.Policy(
                    new LlmHeadroom.Config(fixture.origin() + "/headroom", 5000, false), SIDECAR_TOKEN);
            var original = OpenAiChatJson.request(bytes(CHAT_BODY.formatted(false, OLD)));
            var valid = "t".repeat(126) + "\\uD83C\\uDF10";
            fixture.turnJson.set("\"" + valid + "\"");
            var prepared = headroom.prepare(
                    original,
                    "native-chat",
                    LlmHeadroomTranscript.Wire.CHAT,
                    policy,
                    false,
                    false,
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
                    RequestAbortSignal.NONE,
                    () -> {});
            assertThat(prepared.body().at("/messages/1/content").asText()).isEqualTo("short note");
            for (String invalid : List.of("42", "\" \"", "\"x" + valid + "\"", "\"id\\uD800\"", "\"\\uDC00id\"")) {
                fixture.turnJson.set(invalid);
                assertThatThrownBy(() -> headroom.prepare(
                                original,
                                "native-chat",
                                LlmHeadroomTranscript.Wire.CHAT,
                                policy,
                                false,
                                false,
                                System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
                                RequestAbortSignal.NONE,
                                () -> {}))
                        .as("turn_id %s", invalid)
                        .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> {
                            assertThat(failure.status).isEqualTo(502);
                            assertThat(failure.code).isEqualTo("headroom_error");
                            assertThat(failure.getMessage()).doesNotContain(SIDECAR_TOKEN, OLD, invalid);
                        });
            }
            assertThat(fixture.sidecarCalls).hasValue(6);
        }
    }

    @Test
    void failOpenDoesNotSwallowAConflictBeforeSidecarDispatch() throws Exception {
        try (var fixture = new Fixture();
                var transport = new ApacheLlmTransport(2, Duration.ofSeconds(5))) {
            var headroom = new LlmHeadroom(transport, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            var policy =
                    new LlmHeadroom.Policy(new LlmHeadroom.Config(fixture.origin() + "/headroom", 5000, true), null);
            var conflict = new LlmRegistry.Conflict();
            var body = OpenAiChatJson.request(bytes(CHAT_BODY.formatted(false, OLD)));
            assertThatThrownBy(() -> headroom.prepare(
                            body,
                            "native-chat",
                            LlmHeadroomTranscript.Wire.CHAT,
                            policy,
                            false,
                            false,
                            System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
                            RequestAbortSignal.NONE,
                            () -> {
                                throw conflict;
                            }))
                    .isSameAs(conflict);
            assertThat(fixture.sidecarCalls).hasValue(0);
        }
    }

    @Test
    @Timeout(15)
    void disconnectDuringAuthorizationCancelsBeforeSidecarDispatch() throws Exception {
        var aborted = new CompletableFuture<Void>();
        var authorizing = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var fixture = new Fixture();
                var transport = new ApacheLlmTransport(2, Duration.ofSeconds(5))) {
            var policy =
                    new LlmHeadroom.Policy(new LlmHeadroom.Config(fixture.origin() + "/headroom", 10000, true), null);
            var headroom = new LlmHeadroom(transport, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            var pending = new java.util.concurrent.FutureTask<>(() -> headroom.prepare(
                    OpenAiChatJson.request(bytes(CHAT_BODY.formatted(false, OLD))),
                    "native-chat",
                    LlmHeadroomTranscript.Wire.CHAT,
                    policy,
                    false,
                    false,
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(10),
                    disconnectSignal(aborted),
                    () -> {
                        authorizing.countDown();
                        try {
                            if (!release.await(10, TimeUnit.SECONDS))
                                throw new AssertionError("Authorization gate was never released");
                        } catch (InterruptedException cancelled) {
                            interrupted.countDown();
                            throw cancelled;
                        }
                    }));
            var caller = Thread.ofVirtual().start(pending);
            try {
                assertThat(authorizing.await(4, TimeUnit.SECONDS)).isTrue();
                // Abort only once the caller is awaiting the result, with no HTTP exchange racing cancellation.
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                while (caller.getState() != Thread.State.TIMED_WAITING) {
                    if (pending.isDone() || System.nanoTime() >= deadline)
                        throw new AssertionError("Caller did not wait for authorization");
                    Thread.yield();
                }
                aborted.complete(null);
                assertThatThrownBy(() -> pending.get(2, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(IOException.class)
                        .hasRootCauseMessage("Request aborted");
                assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(fixture.sidecarCalls).hasValue(0);
                assertThat(fixture.upstreamCalls).hasValue(0);
            } finally {
                release.countDown();
                pending.cancel(true);
                assertThat(caller.join(Duration.ofSeconds(2))).isTrue();
            }
        }
    }

    @Test
    @Timeout(15)
    void cancelsAWaitingSidecarWhenTheCallerDisconnects() throws Exception {
        var received = new CountDownLatch(1);
        var released = new CountDownLatch(1);
        var aborted = new CompletableFuture<Void>();
        var signal = disconnectSignal(aborted);
        try (var fixture = new Fixture();
                var transport = new ApacheLlmTransport(2, Duration.ofSeconds(5));
                var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            fixture.onCompress.set(() -> {
                received.countDown();
                try {
                    released.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
            var policy =
                    new LlmHeadroom.Policy(new LlmHeadroom.Config(fixture.origin() + "/headroom", 5000, true), null);
            var headroom = new LlmHeadroom(transport, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            var pending = callers.submit(() -> headroom.prepare(
                    OpenAiChatJson.request(bytes(CHAT_BODY.formatted(false, OLD))),
                    "native-chat",
                    LlmHeadroomTranscript.Wire.CHAT,
                    policy,
                    false,
                    false,
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
                    signal,
                    () -> {}));
            try {
                assertThat(received.await(4, TimeUnit.SECONDS)).isTrue();
                aborted.complete(null);
                assertThatThrownBy(() -> pending.get(2, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(IOException.class);
                assertThat(fixture.upstreamCalls).hasValue(0);
            } finally {
                released.countDown();
            }
        }
    }

    @Test
    @Timeout(15)
    void requestDeadlineInterruptsAuthorizationBeforeTheLongerCompressionTimeout() throws Exception {
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var fixture = new Fixture();
                var transport = new ApacheLlmTransport(2, Duration.ofSeconds(5))) {
            var headroom = new LlmHeadroom(transport, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            var policy = new LlmHeadroom.Policy(
                    new LlmHeadroom.Config(fixture.origin() + "/headroom", 30_000, true), SIDECAR_TOKEN);
            var original = OpenAiChatJson.request(bytes(CHAT_BODY.formatted(false, OLD)));
            var before = original.deepCopy();
            try {
                var prepared = headroom.prepare(
                        original,
                        "native-chat",
                        LlmHeadroomTranscript.Wire.CHAT,
                        policy,
                        false,
                        false,
                        System.nanoTime() + TimeUnit.SECONDS.toNanos(2),
                        RequestAbortSignal.NONE,
                        () -> {
                            try {
                                if (!release.await(10, TimeUnit.SECONDS))
                                    throw new AssertionError("Request deadline did not cancel authorization");
                            } catch (InterruptedException cancelled) {
                                interrupted.countDown();
                                throw cancelled;
                            }
                        });
                assertThat(interrupted.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(prepared.body()).isEqualTo(before);
                assertThat(prepared.turn()).isNull();
                assertThat(fixture.sidecarCalls).hasValue(0);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void strictCompressionRejectsExpiredOrDisallowedRequestsBeforeAuthorization() throws Exception {
        try (var fixture = new Fixture();
                var transport = new ApacheLlmTransport(2, Duration.ofSeconds(5))) {
            var policy = new LlmHeadroom.Policy(
                    new LlmHeadroom.Config(fixture.origin() + "/headroom", 30_000, false), SIDECAR_TOKEN);
            var checks = new AtomicInteger();
            for (boolean expired : List.of(true, false)) {
                Set<String> allowed = expired ? Set.of("127.0.0.1") : Set.of();
                var headroom = new LlmHeadroom(transport, new UpstreamTargetPolicy(allowed, false));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(expired ? -1 : 10);
                assertThatThrownBy(() -> headroom.prepare(
                                OpenAiChatJson.request(bytes(CHAT_BODY.formatted(false, OLD))),
                                "native-chat",
                                LlmHeadroomTranscript.Wire.CHAT,
                                policy,
                                false,
                                false,
                                deadline,
                                RequestAbortSignal.NONE,
                                checks::incrementAndGet))
                        .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> {
                            assertThat(failure.status).isEqualTo(502);
                            assertThat(failure.code).isEqualTo("headroom_error");
                            assertThat(failure.getMessage()).doesNotContain(SIDECAR_TOKEN, OLD, fixture.origin());
                        });
            }
            assertThat(checks).hasValue(0);
            assertThat(fixture.sidecarCalls).hasValue(0);
        }
    }

    private static void exercise(
            Fixture fixture,
            Router router,
            NettyHttp1TestServer gateway,
            String path,
            String admin,
            String bearer,
            JdbcLlmRegistry registry,
            JdbcLlmRegistry replica,
            JdbcLlmUsageStore usage,
            LlmRegistry.Model model)
            throws Exception {
        String config = fixture.origin() + "/headroom";
        for (int timeout : List.of(0, 60_001)) {
            var invalid = (ObjectNode) JSON.readTree(policy(0, config, false, SIDECAR_TOKEN));
            invalid.withObject("/headroom").put("timeout_ms", timeout);
            manage(router, "PUT", path, admin, invalid.toString(), 400);
        }
        manage(router, "PUT", path, admin, policy(0, "https://bad host", false, SIDECAR_TOKEN), 400);
        var accepted = manage(router, "PUT", path, admin, policy(0, config, false, SIDECAR_TOKEN), 200);
        assertThat(accepted.at("/headroom/has_credential").booleanValue()).isTrue();
        assertThat(accepted.toString()).doesNotContain(SIDECAR_TOKEN);
        assertThat(manage(router, "GET", path, admin, "", 200)).isEqualTo(accepted);
        assertThat(replica.chatPolicy(model.teamId(), model.id()).headroom().credential())
                .isEqualTo(SIDECAR_TOKEN);
        manage(router, "PUT", path, admin, policy(1, fixture.origin() + "/moved", false, null), 400);

        var original = CHAT_BODY.formatted(false, OLD);
        var buffered = gateway.post(CHAT, bearer, original);
        assertThat(buffered.statusCode()).as(buffered.body()).isEqualTo(200);
        assertThat(buffered.headers().firstValue("x-clever-cache")).isEmpty();
        assertThat(fixture.sidecar.get().at("/model").asText()).isEqualTo("native-chat");
        assertThat(fixture.sidecar.get().at("/gateway/can_redrive").booleanValue())
                .isFalse();
        assertThat(fixture.sidecar.get().at("/gateway/can_relay_response").booleanValue())
                .isFalse();
        assertThat(fixture.sidecar.get().toString())
                .doesNotContain(
                        "private-data",
                        "temperature",
                        "tools\":",
                        "latest tool result",
                        "latest request",
                        "original instruction");
        assertThat(fixture.sidecar.get().at("/messages/1/content").asText())
                .isEqualTo(OLD.replace("private-data", "[REDACTED]"));
        assertThat(fixture.sidecar.get().at("/messages/2/tool_calls/0/id").asText())
                .isEqualTo("call_1");
        assertThat(fixture.sidecarAuth.get()).isEqualTo("Bearer " + SIDECAR_TOKEN);
        assertThat(fixture.upstreamAuth.get()).isEqualTo("Bearer test-provider-credential");
        assertThat(fixture.upstream.get().at("/messages/1/content").asText()).isEqualTo("short note");
        assertThat(fixture.upstream.get().at("/messages/0/content").asText()).isEqualTo("original instruction");
        assertThat(fixture.upstream.get().at("/messages/2/tool_calls/0/id").asText())
                .isEqualTo("call_1");
        assertThat(fixture.upstream.get().at("/messages/3/content").asText()).isEqualTo("latest tool result");
        assertThat(fixture.upstream.get().at("/messages/4/content").asText()).isEqualTo("latest request");
        assertThat(fixture.upstream.get().at("/tools/0/function/name").asText()).isEqualTo("lookup");
        assertThat(fixture.upstream.get().path("temperature").doubleValue()).isEqualTo(0.4);
        var stream = gateway.post(CHAT, bearer, CHAT_BODY.formatted(true, OLD));
        assertThat(stream.statusCode()).as(stream.body()).isEqualTo(200);
        assertThat(stream.body()).contains("stream reply", "data: [DONE]");
        assertThat(fixture.sidecar.get().path("stream").booleanValue()).isTrue();
        assertThat(fixture.upstream.get().at("/messages/1/content").asText()).isEqualTo("short note");
        assertThat(fixture.sidecarCalls).hasValue(2);

        String blocked = CHAT_BODY.formatted(false, "do-not-send");
        assertThat(gateway.post(CHAT, bearer, blocked).statusCode()).isEqualTo(422);
        assertThat(gateway.post("/chat", bearer, blocked).statusCode()).isEqualTo(422);
        assertThat(fixture.sidecarCalls).hasValue(2);
        var shortRequest = gateway.post(
                CHAT, bearer, "{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"only turn\"}]}");
        assertThat(shortRequest.statusCode()).isEqualTo(200);
        assertThat(fixture.sidecarCalls).hasValue(2);
        assertThat(fixture.upstreamCalls).hasValue(3);

        for (Mode mode : List.of(Mode.MARKER, Mode.SHAPE, Mode.TOKEN_COUNT, Mode.UNAVAILABLE, Mode.TRUNCATED)) {
            fixture.mode.set(mode);
            int compressions = fixture.sidecarCalls.get();
            var failure = gateway.post(CHAT, bearer, original);
            assertThat(fixture.sidecarCalls).hasValue(compressions + 1);
            assertThat(failure.statusCode()).as(failure.body()).isEqualTo(502);
            assertThat(JSON.readTree(failure.body()).at("/error/code").asText()).isEqualTo("headroom_error");
        }
        assertThat(fixture.upstreamCalls).hasValue(3);
        assertThat(usage.aggregate(model.teamId(), null, model.id()).attempts()).isEqualTo(3);

        fixture.mode.set(Mode.TRANSFORM);
        fixture.turnJson.set("\"turn-\\uDC00\"");
        var malformed = gateway.post(CHAT, bearer, original);
        assertThat(malformed.statusCode()).isEqualTo(502);
        assertThat(JSON.readTree(malformed.body()).at("/error/code").asText()).isEqualTo("headroom_error");
        assertThat(fixture.upstreamCalls).hasValue(3);
        assertThat(usage.aggregate(model.teamId(), null, model.id()).attempts()).isEqualTo(3);
        fixture.turnJson.set("\"turn-1\"");

        fixture.mode.set(Mode.GUARD);
        assertThat(gateway.post(CHAT, bearer, original).statusCode()).isEqualTo(422);
        int guarded = fixture.sidecarCalls.get();
        assertThat(gateway.post("/chat", bearer, original).statusCode()).isEqualTo(422);
        assertThat(fixture.sidecarCalls).hasValue(guarded + 1);
        assertThat(fixture.sidecar.get().toString()).doesNotContain("private-data");
        assertThat(fixture.upstreamCalls).hasValue(3);

        manage(router, "PUT", path, admin, policy(1, config, true, null), 200);
        for (Mode mode : List.of(Mode.UNAVAILABLE, Mode.TRUNCATED)) {
            fixture.mode.set(mode);
            int providers = fixture.upstreamCalls.get();
            int compressions = fixture.sidecarCalls.get();
            var fallback = gateway.post(CHAT, bearer, original);
            assertThat(fallback.statusCode()).as(fallback.body()).isEqualTo(200);
            assertThat(fixture.sidecarCalls).hasValue(compressions + 1);
            assertThat(fixture.upstreamCalls).hasValue(providers + 1);
            assertThat(fixture.upstream.get().at("/messages/1/content").asText())
                    .startsWith("An old verbose note")
                    .doesNotContain("private-data");
        }
        assertThat(usage.aggregate(model.teamId(), null, model.id()).attempts()).isEqualTo(5);

        fixture.mode.set(Mode.TRANSFORM);
        fixture.onCompress.set(() -> {
            try {
                registry.replaceChatPolicy(model.teamId(), model.id(), new LlmRegistry.ChatPolicy(2, null, 0));
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
        });
        assertThat(gateway.post(CHAT, bearer, original).statusCode()).isEqualTo(409);
        assertThat(fixture.upstreamCalls).hasValue(5);
    }

    private static String policy(long version, String base, boolean failOpen, String secret) {
        var body = (ObjectNode)
                JSON.readTree(
                        """
                {"cache_ttl_seconds":60, "guardrails":{"mode":"enforce", "rules":[
                  {"direction":"input","action":"redact","literal":"private-data"},
                  {"direction":"input","action":"block","literal":"do-not-send"}
                ]}}
                """);
        body.put("version", version);
        var headroom = body.putObject("headroom")
                .put("api_base", base)
                .put("fail_open", failOpen)
                .put("timeout_ms", 2_000);
        if (secret != null) headroom.put("credential", secret);
        return body.toString();
    }

    private static JsonNode manage(Router router, String method, String path, String token, String body, int status)
            throws Exception {
        var entry = router.lookup(method, path);
        var request = new GatewayRequest(
                        method,
                        path,
                        null,
                        Map.of(
                                "authorization",
                                List.of("Bearer " + token),
                                "content-type",
                                List.of("application/json")),
                        bytes(body),
                        null)
                .withPathParams(entry.pathParams());
        var result = entry.handler().handle(request);
        var response = JSON.readTree(result.body());
        assertThat(result.status()).as(response.toString()).isEqualTo(status);
        assertThat(result.headers()).containsEntry("cache-control", "no-store");
        return response;
    }

    private enum Mode {
        TRANSFORM,
        MARKER,
        SHAPE,
        TOKEN_COUNT,
        UNAVAILABLE,
        TRUNCATED,
        GUARD
    }

    private static final class Fixture implements AutoCloseable {
        private final HttpServer server;
        private final AtomicInteger sidecarCalls = new AtomicInteger();
        private final AtomicInteger upstreamCalls = new AtomicInteger();
        private final AtomicReference<JsonNode> sidecar = new AtomicReference<>();
        private final AtomicReference<JsonNode> upstream = new AtomicReference<>();
        private final AtomicReference<String> sidecarAuth = new AtomicReference<>();
        private final AtomicReference<String> upstreamAuth = new AtomicReference<>();
        private final AtomicReference<Mode> mode = new AtomicReference<>(Mode.TRANSFORM);
        private final AtomicReference<String> turnJson = new AtomicReference<>("\"turn-1\"");
        private final AtomicReference<Runnable> onCompress = new AtomicReference<>();

        Fixture() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/headroom/v1/compress", this::compress);
            server.createContext(CHAT, this::complete);
            server.start();
        }

        String origin() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        private void compress(HttpExchange exchange) throws IOException {
            try (exchange) {
                sidecarCalls.incrementAndGet();
                sidecarAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                var request = JSON.readTree(exchange.getRequestBody().readAllBytes());
                sidecar.set(request);
                var action = onCompress.getAndSet(null);
                if (action != null) action.run();
                Mode selected = mode.get();
                if (selected == Mode.UNAVAILABLE) {
                    reply(exchange, 503, "application/json", "{}");
                    return;
                }
                var response = JSON.createObjectNode()
                        .put("wire_shape", "messages")
                        .put("turn_id", "turn-1")
                        .put("tokens_before", 100)
                        .put("tokens_after", selected == Mode.TOKEN_COUNT ? -1 : 60);
                response.putArray("obligations");
                var messages = request.path("messages").deepCopy();
                ((ObjectNode) messages.get(0)).put("content", "changed instruction");
                ((ObjectNode) messages.get(1))
                        .put(
                                "content",
                                switch (selected) {
                                    case MARKER -> "<<ccr:payload>>";
                                    case GUARD -> "do-not-send";
                                    default -> "short note";
                                });
                ((ObjectNode) messages.get(3)).put("content", "do not change this tool result");
                ((ObjectNode) messages.get(4)).put("content", "changed latest turn");
                if (selected == Mode.SHAPE) ((ObjectNode) messages.get(3)).put("tool_call_id", "different");
                response.putObject("body").put("temperature", 2).set("messages", messages);
                if (selected == Mode.TRUNCATED) {
                    // Send complete JSON so only HTTP framing can reveal the premature EOF.
                    var full = bytes(response.toString());
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.getResponseHeaders().set("Connection", "close");
                    exchange.sendResponseHeaders(200, full.length + 1L);
                    exchange.getResponseBody().write(full);
                    exchange.getResponseBody().flush();
                    return;
                }
                // Insert raw JSON so an encoder cannot repair an invalid surrogate before the test.
                reply(exchange, 200, "application/json", response.toString().replace("\"turn-1\"", turnJson.get()));
            }
        }

        private void complete(HttpExchange exchange) throws IOException {
            try (exchange) {
                upstreamCalls.incrementAndGet();
                upstreamAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                var request = JSON.readTree(exchange.getRequestBody().readAllBytes());
                upstream.set(request);
                if (request.path("stream").asBoolean(false)) {
                    reply(
                            exchange,
                            200,
                            "text/event-stream",
                            """
                            data: {"id":"stream","object":"chat.completion.chunk","model":"native-chat","created":1,"choices":[{"index":0,"delta":{"role":"assistant","content":"stream reply"},"finish_reason":null}]}

                            data: {"id":"stream","object":"chat.completion.chunk","model":"native-chat","created":1,"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                            data: [DONE]

                            """);
                    return;
                }
                reply(
                        exchange,
                        200,
                        "application/json",
                        """
                        {"id":"completion","object":"chat.completion","model":"native-chat","created":1,
                         "choices":[{"index":0,"message":{"role":"assistant","content":"answer"},"finish_reason":"stop"}]}
                        """);
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    private static void reply(HttpExchange exchange, int status, String mediaType, String value) throws IOException {
        byte[] body = bytes(value);
        exchange.getResponseHeaders().set("Content-Type", mediaType);
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
