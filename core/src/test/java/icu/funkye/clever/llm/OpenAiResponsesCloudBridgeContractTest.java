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
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.HttpPreRequestContext;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginExecutionSettings;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.plugins.PluginRegistry;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;

class OpenAiResponsesCloudBridgeContractTest {
    private static final String BEDROCK_MODEL = "anthropic.claude-3-haiku-20240307-v1:0";
    private static final String VERTEX_MODEL = "gemini-2.5-flash";
    private static final String VERTEX_PATH = "/v1/projects/fixture-project/locations/us-central1";
    private static final String ANSWER = "The cloud reply.";
    private static final String INPUT =
            """
            {"model":"%s","stream":%b,"store":false,"max_output_tokens":32,"input":"A question.",
             "tools":[{"type":"function","name":"lookup","parameters":{"type":"object"}}]}
            """;
    private static final String BEDROCK_SECRET =
            """
            {"region":"us-east-1","access_key_id":"AKIAIOSFODNN7EXAMPLE",
             "secret_access_key":"wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY","session_token":"test-session"}
            """;
    private static final String AZURE_REPLY =
            """
            {"object":"chat.completion","id":"upstream","created":1,"model":"private",
             "choices":[{"index":0,"message":{"role":"assistant","content":"The cloud reply."},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}
            """;
    private static final String NATIVE_REPLY =
            """
            {"id":"resp_native","object":"response","created_at":1,"model":"native-deployment","status":"completed",
             "output":[{"type":"message","id":"msg_native","status":"completed","role":"assistant",
             "content":[{"type":"output_text","text":"The cloud reply."}]}],
             "usage":{"input_tokens":3,"output_tokens":2,"total_tokens":5}}
            """;
    private static final String CHAT_STREAM =
            """
            data: {"object":"chat.completion.chunk","id":"upstream","created":1,"model":"private","choices":[{"index":0,"delta":{"role":"assistant","content":"The cloud reply."},"finish_reason":null}]}

            data: {"object":"chat.completion.chunk","id":"upstream","created":1,"model":"private","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

            data: {"object":"chat.completion.chunk","id":"upstream","created":1,"model":"private","choices":[],"usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}

            data: [DONE]

            """;
    private static final String AZURE_STREAM = "data: {\"choices\":[],\"prompt_filter_results\":[]}\n\n" + CHAT_STREAM;
    private static final String VERTEX_REPLY =
            """
            {"candidates":[{"content":{"role":"model","parts":[{"text":"The cloud reply."}]},"finishReason":"STOP"}],
             "usageMetadata":{"promptTokenCount":3,"candidatesTokenCount":2,"totalTokenCount":5}}
            """;
    private static final String VERTEX_STREAM =
            """
            data: {"candidates":[{"content":{"role":"model","parts":[{"text":"The cloud reply."}]}}]}

            data: {"candidates":[{"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":3,"candidatesTokenCount":2,"totalTokenCount":5}}

            """;
    private static final String BEDROCK_REPLY =
            """
            {"output":{"message":{"role":"assistant","content":[{"text":"The cloud reply."}]}},
             "stopReason":"end_turn","usage":{"inputTokens":3,"outputTokens":2,"totalTokens":5}}
            """;

    @Test
    void bridgesCloudJsonAndNativeStreamsThroughAuthorizedResponsesAliases() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        var timeout = Duration.ofSeconds(5);
        var deny = new AtomicBoolean();
        var plugin = new CleverPlugin() {
            public String name() {
                return "instruction-policy-test";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.HTTP_PRE_REQUEST);
            }

            public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
                var headers = context.headers();
                if (deny.get() && context.path().equals("/v1/responses"))
                    headers.put("authorization", "Bearer replaced-by-plugin");
                return PluginDecision.allow(headers);
            }
        };
        try (var plugins = new PluginPipeline(
                        new PluginRegistry(true, List.of(plugin)), new PluginExecutionSettings(Duration.ofSeconds(1)));
                var fixture = new Fixture();
                var db = new HikariDataSource(config);
                var transport = new ApacheLlmTransport(2, timeout);
                var adapter = new OpenAiChatAdapter(
                        transport,
                        timeout,
                        65536,
                        65536,
                        PlatformRuntimeMetrics.disabled(),
                        new JdbcLlmUsageStore(db))) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("cloud-responses-owner", null, null, "hash", false, List.of());
            String team = identities
                    .createTeam("cloud-responses", "", owner.id(), List.of())
                    .id();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            var azure = model(registry, team, "azure", "azure-openai", fixture.origin, "deployment", "fixture-key");
            var bedrock = model(
                    registry, team, "bedrock", "bedrock", fixture.origin + "/bedrock", BEDROCK_MODEL, BEDROCK_SECRET);
            var vertex = model(
                    registry,
                    team,
                    "vertex",
                    "vertex",
                    fixture.origin + VERTEX_PATH,
                    VERTEX_MODEL,
                    fixture.vertexSecret());
            var vertexText = saveModel(registry, team, "vertex-text", vertex.providerId(), "gemini-3.5-flash");
            var nativeProvider = new LlmRegistry.Provider(
                    UUID.randomUUID().toString(), team, "native", fixture.origin + "/native", "openai", true, true, 0);
            registry.createProvider(nativeProvider, "native-key");
            var nativePdf = saveModel(
                    registry, team, "native-pdf", nativeProvider.id(), "gpt-4o", LlmRegistry.Capability.RESPONSES);
            var chatPdf = saveModel(registry, team, "chat-pdf", nativeProvider.id(), "gpt-4o");
            var configuredChat = saveModel(
                    registry, team, "configured-chat", nativeProvider.id(), "gpt-4o", LlmRegistry.Capability.CHAT);
            var nativeAudio = saveModel(
                    registry,
                    team,
                    "native-audio",
                    nativeProvider.id(),
                    "gpt-audio-1.5",
                    LlmRegistry.Capability.RESPONSES);
            var autoAudio = saveModel(
                    registry,
                    team,
                    "auto-audio",
                    nativeProvider.id(),
                    "gpt-audio-1.5",
                    LlmRegistry.Capability.RESPONSES_AUTO);
            var azureAudio = model(
                    registry,
                    team,
                    "azure-audio",
                    "azure-openai",
                    fixture.origin + "?api-version=v1",
                    "gpt-audio-mini",
                    "fixture-key");
            var datedAudio = saveModel(registry, team, "dated-audio", azure.providerId(), "gpt-audio-mini");
            var headroom =
                    new LlmHeadroom.Policy(new LlmHeadroom.Config(fixture.origin + "/headroom", 1000, false), null);
            for (var configured : List.of(nativePdf, chatPdf, autoAudio, azureAudio)) {
                registry.replaceChatPolicy(
                        configured, new LlmRegistry.ChatPolicy(0, null, 0, null, null, null, null, null, headroom));
            }
            var alternateProvider = new LlmRegistry.Provider(
                    UUID.randomUUID().toString(),
                    team,
                    "alternate",
                    fixture.origin + "/alternate",
                    "openai",
                    true,
                    true,
                    0);
            registry.createProvider(alternateProvider, "alternate-key");
            var mixed = new LlmRegistry.Model(
                    UUID.randomUUID().toString(),
                    team,
                    "mixed",
                    nativeProvider.id(),
                    "native-deployment",
                    true,
                    0,
                    LlmRegistry.Capability.RESPONSES_AUTO);
            registry.createModel(mixed);
            registry.replaceFallbacks(
                    team, mixed.id(), 0, List.of(new LlmRegistry.Target(azure.providerId(), "deployment")));
            var bedrockChat = new LlmRegistry.Model(
                    UUID.randomUUID().toString(),
                    team,
                    "native-chat",
                    bedrock.providerId(),
                    BEDROCK_MODEL,
                    true,
                    0,
                    LlmRegistry.Capability.CHAT);
            registry.createModel(bedrockChat);
            var bedrockPdf = saveModel(
                    registry, team, "bedrock-pdf", bedrock.providerId(), "us.anthropic.claude-haiku-4-5-20251001-v1:0");
            var claudeProvider = new LlmRegistry.Provider(
                    UUID.randomUUID().toString(),
                    team,
                    "effort-claude",
                    fixture.origin + "/claude",
                    "anthropic",
                    true,
                    true,
                    0);
            registry.createProvider(claudeProvider, "fixture-claude-key");
            var claude = new LlmRegistry.Model(
                    UUID.randomUUID().toString(),
                    team,
                    "effort-claude",
                    claudeProvider.id(),
                    "claude-opus-4-6",
                    true,
                    0,
                    LlmRegistry.Capability.CHAT);
            registry.createModel(claude);
            var jwt = new LocalJwtService(Optional.of("cloud-responses-test-signing-key-longer-than-32"));
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
            var auth = new AuthService(CleverConfig.fromSystem(), jwt, new JdbcApiTokenStore(db), identities, sessions);
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    UUID.randomUUID().toString(),
                    owner.id(),
                    "cloud-responses",
                    Set.of("llm.invoke"),
                    Set.of(team),
                    false,
                    now,
                    now + 3600,
                    null);
            registry.issue(
                    token,
                    Set.of(
                            azure.id(),
                            bedrock.id(),
                            vertex.id(),
                            vertexText.id(),
                            bedrockChat.id(),
                            bedrockPdf.id(),
                            mixed.id(),
                            nativePdf.id(),
                            chatPdf.id(),
                            configuredChat.id(),
                            nativeAudio.id(),
                            autoAudio.id(),
                            azureAudio.id(),
                            datedAudio.id(),
                            claude.id()));
            var router = new Router(PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled(), plugins);
            var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            new OpenAiApi(new LlmCallerAccess(auth, registry, targets), adapter, 65536).register(router);
            new LlmManagementApi(
                            auth, registry, targets, new AuditTrailService(new JdbcAuditTrailStore(db), identities))
                    .register(router);
            String session = sessions.issue(jwt, owner.id(), null, owner.version(), now, now + 3600)
                    .token();
            String bearer = jwt.issueApiToken(token);
            String route = "/v1/responses";
            try (var gateway = new NettyHttp1TestServer(router)) {
                assertThat(gateway.post(route, bearer, INPUT.formatted("vertex-text", false))
                                .statusCode())
                        .isEqualTo(400);
                var image = gateway.post(
                        route,
                        bearer,
                        """
                        {"model":"azure","input":[{"role":"user","content":[
                          {"type":"input_image","image_url":"https://example.invalid/image.png"}]}]}
                        """);
                assertThat(image.statusCode()).isEqualTo(400);
                assertThat(fixture.calls).isEmpty();

                for (var model : List.of(azure, bedrock, vertex)) {
                    var json = gateway.post(route, bearer, INPUT.formatted(model.name(), false));
                    assertThat(json.statusCode()).as(json.body()).isEqualTo(200);
                    assertReply(JSON.readTree(json.body()), model.name());
                    assertRequest(fixture.calls.remove(), model.name(), false);
                    var stream = gateway.post(route, bearer, INPUT.formatted(model.name(), true));
                    assertThat(stream.statusCode()).as(stream.body()).isEqualTo(200);
                    assertStreamReply(stream.body(), model.name());
                    assertRequest(fixture.calls.remove(), model.name(), true);
                }
                verifyMixedResponses(gateway, bearer, route, fixture);
                verifyInlineImages(gateway, bearer, route, fixture);
                verifyInlineAudioAndPdf(gateway, bearer, route, fixture);
                verifySurfaceOverrides(
                        gateway,
                        bearer,
                        router,
                        session,
                        team,
                        mixed,
                        azure,
                        bedrock,
                        alternateProvider,
                        fixture,
                        adapter.usageStore(),
                        deny);

                verifyAnthropicEffort(gateway, bearer, router, session, team, claude, fixture);

                var rawChat = gateway.post(
                        "/v1/chat/completions",
                        bearer,
                        """
                        {"model":"native-chat","stream":true,"stream_options":{"include_usage":true},
                         "messages":[{"role":"user","content":"Question"}]}
                        """);
                assertThat(rawChat.statusCode()).as(rawChat.body()).isEqualTo(200);
                assertThat(rawChat.body())
                        .contains(ANSWER, "[DONE]", "\"total_tokens\":5")
                        .doesNotContain("response.completed");
                assertThat(fixture.calls.remove().path()).endsWith("/converse-stream");
                assertThat(fixture.calls).isEmpty();
                verifyProviderParameters(
                        gateway, bearer, router, session, team, nativeProvider, claudeProvider, fixture);
            }
        }
    }

    private static void verifyProviderParameters(
            NettyHttp1TestServer gateway,
            String bearer,
            Router router,
            String session,
            String team,
            LlmRegistry.Provider nativeProvider,
            LlmRegistry.Provider claudeProvider,
            Fixture fixture)
            throws Exception {
        String path = "/teams/" + team + "/llm/providers/" + nativeProvider.id();
        var configured = manage(
                router,
                "PUT",
                path,
                session,
                """
                {"version":0,"request_parameters":{
                  "param_renames":{"max_completion_tokens":"max_tokens","max_output_tokens":"max_tokens"},
                  "param_constraints":{"temperature_min":0.2,"temperature_max":0.7},
                  "default_body_fields":{"temperature":0.9,"top_p":0.8,"presence_penalty":1}
                }}
                """);
        assertThat(configured.status()).isEqualTo(400);
        configured = manage(
                router,
                "PUT",
                path,
                session,
                """
                {"version":0,"request_parameters":{
                  "param_renames":{"max_completion_tokens":"max_tokens"},
                  "param_constraints":{"temperature_min":0.2,"temperature_max":0.7},
                  "default_body_fields":{"temperature":0.9,"top_p":0.8,"presence_penalty":1}
                }}
                """);
        assertThat(configured.status()).isEqualTo(200);
        var managed = JSON.readTree(manage(router, "GET", path, session, "").body());
        assertThat(managed.at("/request_parameters/param_renames/max_completion_tokens")
                        .textValue())
                .isEqualTo("max_tokens");
        assertThat(managed.has("secret")).isFalse();
        var chat = gateway.post(
                "/v1/chat/completions",
                bearer,
                """
                {"model":"configured-chat","max_completion_tokens":32,"temperature":1.5,
                 "messages":[{"role":"user","content":"Question"}]}
                """);
        assertThat(chat.statusCode()).as(chat.body()).isEqualTo(200);
        var call = fixture.calls.remove();
        assertThat(call.path()).isEqualTo("/native/chat/completions");
        assertThat(call.authorization()).isEqualTo("Bearer native-key");
        assertThat(call.body().path("model").textValue()).isEqualTo("gpt-4o");
        assertThat(call.body().path("max_tokens").intValue()).isEqualTo(32);
        assertThat(call.body().has("max_completion_tokens")).isFalse();
        assertThat(call.body().path("temperature").doubleValue()).isEqualTo(0.7);
        assertThat(call.body().path("top_p").doubleValue()).isEqualTo(0.8);
        assertThat(call.body().path("presence_penalty").intValue()).isEqualTo(1);
        var responses = gateway.post(
                "/v1/responses",
                bearer,
                """
                {"model":"native-pdf","input":"Question","max_output_tokens":32,"top_p":0.4}
                """);
        assertThat(responses.statusCode()).as(responses.body()).isEqualTo(200);
        call = fixture.calls.remove();
        assertThat(call.path()).isEqualTo("/native/responses");
        assertThat(call.body().path("temperature").doubleValue()).isEqualTo(0.9);
        assertThat(call.body().path("top_p").doubleValue()).isEqualTo(0.4);
        assertThat(call.body().has("presence_penalty")).isFalse();
        assertThat(call.body().path("max_output_tokens").intValue()).isEqualTo(32);
        assertThat(call.body().path("store").asBoolean(true)).isFalse();

        path = "/teams/" + team + "/llm/providers/" + claudeProvider.id();
        assertThat(manage(
                                router,
                                "PUT",
                                path,
                                session,
                                """
                {"version":0,"request_parameters":{"default_body_fields":{"model":"unauthorized"}}}
                """)
                        .status())
                .isEqualTo(400);
        assertThat(manage(
                                router,
                                "PUT",
                                path,
                                session,
                                """
                {"version":0,"request_parameters":{"default_body_fields":{"top_k":4}}}
                """)
                        .status())
                .isEqualTo(200);
        var messages = gateway.post(
                "/v1/messages?beta=true",
                bearer,
                """
                {"model":"effort-claude","max_tokens":32,"messages":[{"role":"user","content":"Hello"}]}
                """);
        assertThat(messages.statusCode()).as(messages.body()).isEqualTo(200);
        call = fixture.calls.remove();
        assertThat(call.path()).isEqualTo("/claude/messages?beta=true");
        assertThat(call.body().path("top_k").intValue()).isEqualTo(4);
        assertThat(manage(
                                router,
                                "PUT",
                                path,
                                session,
                                """
                {"version":0,"request_parameters":{}}
                """)
                        .status())
                .isEqualTo(409);
        assertThat(manage(
                                router,
                                "PUT",
                                path,
                                session,
                                """
                {"version":1,"request_parameters":{}}
                """)
                        .status())
                .isEqualTo(200);
        var reset = JSON.readTree(manage(router, "GET", path, session, "").body());
        assertThat(reset.has("request_parameters")).isFalse();
        assertThat(fixture.calls).isEmpty();
    }

    private static void verifyMixedResponses(NettyHttp1TestServer gateway, String bearer, String route, Fixture fixture)
            throws Exception {
        var nativeOnly = gateway.post(route, bearer, INPUT.formatted("mixed", false));
        assertThat(nativeOnly.statusCode()).as(nativeOnly.body()).isEqualTo(200);
        assertReply(JSON.readTree(nativeOnly.body()), "mixed");
        var first = fixture.calls.remove();
        assertThat(first.path()).isEqualTo("/native/responses");
        assertThat(first.authorization()).isEqualTo("Bearer native-key");
        assertThat(first.body().path("model").textValue()).isEqualTo("native-deployment");
        assertThat(fixture.calls).isEmpty();

        for (boolean streaming : List.of(false, true)) {
            var fallback = gateway.post(
                    route, bearer, INPUT.formatted("mixed", streaming).replace("A question.", "Rate limit primary."));
            assertThat(fallback.statusCode()).as(fallback.body()).isEqualTo(200);
            if (streaming) assertThat(fallback.body()).contains("event: response.completed", ANSWER);
            else assertReply(JSON.readTree(fallback.body()), "mixed");
            assertThat(fixture.calls.remove().path()).isEqualTo("/native/responses");
            assertThat(fixture.calls.remove().path())
                    .isEqualTo("/openai/deployments/deployment/chat/completions?api-version=2024-10-21");
        }

        var reasoning = gateway.post(
                route,
                bearer,
                """
                {"model":"mixed","input":"Rate limit primary.","reasoning":{"effort":"high"}}
                """);
        assertThat(reasoning.statusCode()).isEqualTo(429);
        assertThat(fixture.calls.remove().body().at("/reasoning/effort").textValue())
                .isEqualTo("high");
        assertThat(fixture.calls).isEmpty();

        var lite = gateway.post(
                route,
                bearer,
                """
                {"model":"mixed","input":[{"type":"additional_tools","tools":[
                   {"type":"function","name":"lookup","parameters":{"type":"object"}}]},
                   {"type":"message","role":"user","content":"A question."}]}
                """);
        assertThat(lite.statusCode()).as(lite.body()).isEqualTo(200);
        assertReply(JSON.readTree(lite.body()), "mixed");
        var chat = fixture.calls.remove();
        assertThat(chat.path()).isEqualTo("/native/chat/completions");
        assertThat(chat.body().at("/tools/0/function/name").textValue()).isEqualTo("lookup");
        assertThat(fixture.calls).isEmpty();
    }

    private static void verifySurfaceOverrides(
            NettyHttp1TestServer gateway,
            String bearer,
            Router router,
            String session,
            String team,
            LlmRegistry.Model mixed,
            LlmRegistry.Model azure,
            LlmRegistry.Model bedrock,
            LlmRegistry.Provider alternate,
            Fixture fixture,
            LlmUsageStore usage,
            AtomicBoolean deny)
            throws Exception {
        String policy = "/teams/" + team + "/llm/models/" + mixed.id() + "/fallbacks";
        String explicit = "/teams/" + team + "/llm/models/" + azure.id() + "/fallbacks";
        assertThat(manage(
                                router,
                                "PUT",
                                explicit,
                                session,
                                "{\"version\":0,\"targets\":[],\"primary_responses_surface\":\"bridge\"}")
                        .status())
                .isEqualTo(400);
        var edit = JSON.createObjectNode().put("version", 1).put("primary_responses_surface", "bridge");
        var target = edit.putArray("targets")
                .addObject()
                .put("provider_id", bedrock.providerId())
                .put("provider_model", BEDROCK_MODEL)
                .put("responses_surface", "native");
        assertThat(manage(router, "PUT", policy, session, edit.toString()).status())
                .isEqualTo(400);
        target.put("provider_id", alternate.id()).put("provider_model", "alternate");
        assertThat(manage(router, "PUT", policy, session, edit.toString()).status())
                .isEqualTo(200);
        var configured =
                JSON.readTree(manage(router, "GET", policy, session, "").body());
        assertThat(configured.path("primary_responses_surface").textValue()).isEqualTo("bridge");
        assertThat(configured.at("/targets/0/responses_surface").textValue()).isEqualTo("native");
        assertThat(manage(router, "PUT", policy, session, edit.toString()).status())
                .isEqualTo(409);

        String endpoint = "/v1/responses";
        var first = gateway.post(endpoint, bearer, INPUT.formatted("mixed", true));
        assertThat(first.statusCode()).as(first.body()).isEqualTo(200);
        assertThat(first.body()).contains("response.completed", ANSWER);
        assertThat(fixture.calls.remove().path()).isEqualTo("/native/chat/completions");
        assertThat(fixture.calls).isEmpty();
        String reject = INPUT.formatted("mixed", false).replace("A question.", "Rate limit primary.");
        var nativeFallback = gateway.post(endpoint, bearer, reject);
        assertThat(nativeFallback.statusCode()).as(nativeFallback.body()).isEqualTo(200);
        assertReply(JSON.readTree(nativeFallback.body()), "mixed");
        assertThat(fixture.calls.remove().path()).isEqualTo("/native/chat/completions");
        var fallback = fixture.calls.remove();
        assertThat(fallback.path()).isEqualTo("/alternate/responses");
        assertThat(fallback.authorization()).isEqualTo("Bearer alternate-key");
        var receipt = nativeFallback.headers().firstValue("x-clever-request-id").orElseThrow();
        assertThat(usage.diagnostics(team, receipt))
                .extracting(LlmUsageStore.Attempt::providerId)
                .containsExactly(mixed.providerId(), alternate.id());

        edit.put("version", 2).put("primary_responses_surface", "native");
        target.remove("responses_surface");
        assertThat(manage(router, "PUT", policy, session, edit.toString()).status())
                .isEqualTo(200);
        var bridgeTools = gateway.post(
                endpoint,
                bearer,
                """
                {"model":"mixed","input":[{"type":"additional_tools","tools":[
                   {"type":"function","name":"lookup","parameters":{"type":"object"}}]},
                   {"type":"message","role":"user","content":"A question."}]}
                """);
        assertThat(bridgeTools.statusCode()).isEqualTo(400);
        assertThat(fixture.calls).isEmpty();

        edit.put("version", 3);
        target.put("responses_surface", "bridge").put("mid_conversation_system", "as_user");
        var updateStatus = new AtomicReference<Integer>();
        fixture.beforeNativeRejection.set(() -> {
            try {
                updateStatus.set(
                        manage(router, "PUT", policy, session, edit.toString()).status());
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
        });
        assertThat(gateway.post(endpoint, bearer, reject).statusCode()).isEqualTo(403);
        assertThat(updateStatus.get()).isEqualTo(200);
        assertThat(fixture.calls.remove().path()).isEqualTo("/native/responses");
        assertThat(fixture.calls).isEmpty();
        var finalResponse = gateway.post(endpoint, bearer, reject);
        assertThat(finalResponse.statusCode()).as(finalResponse.body()).isEqualTo(200);
        assertReply(JSON.readTree(finalResponse.body()), "mixed");
        assertThat(fixture.calls.remove().path()).isEqualTo("/native/responses");
        assertThat(fixture.calls.remove().path()).isEqualTo("/alternate/chat/completions");
        assertThat(fixture.calls).isEmpty();
        edit.put("version", 4).put("primary_responses_surface", "auto");
        target.put("responses_surface", "auto");
        assertThat(manage(router, "PUT", policy, session, edit.toString()).status())
                .isEqualTo(200);
        var reset = JSON.readTree(manage(router, "GET", policy, session, "").body());
        assertThat(reset.has("primary_responses_surface")).isFalse();
        assertThat(reset.at("/targets/0").has("responses_surface")).isFalse();
        edit.put("version", 5);
        edit.putObject("primary_effort_mapping").put("medium", "high").put("high", "max");
        target.put("responses_surface", "bridge").putObject("effort_mapping").put("medium", "low");
        assertThat(manage(router, "PUT", policy, session, edit.toString()).status())
                .isEqualTo(200);
        var effort = gateway.post(
                endpoint,
                bearer,
                """
                {"model":"mixed","input":"Rate limit primary.","reasoning":{"effort":"medium"}}
                """);
        assertThat(effort.statusCode()).as(effort.body()).isEqualTo(200);
        var primaryAttempt = fixture.calls.remove();
        assertThat(primaryAttempt.path()).isEqualTo("/native/responses");
        assertThat(primaryAttempt.body().at("/reasoning/effort").textValue()).isEqualTo("high");
        var bridgedAttempt = fixture.calls.remove();
        assertThat(bridgedAttempt.path()).isEqualTo("/alternate/chat/completions");
        assertThat(bridgedAttempt.body().path("reasoning_effort").textValue()).isEqualTo("low");
        assertThat(fixture.calls).isEmpty();

        edit.put("version", 6);
        edit.putObject("primary_effort_mapping").put("*", "max").put("", "medium");
        target.putObject("effort_mapping").putNull("*").put("", "low");
        assertThat(manage(router, "PUT", policy, session, edit.toString()).status())
                .isEqualTo(200);
        var configuredMappings =
                JSON.readTree(manage(router, "GET", policy, session, "").body());
        assertThat(configuredMappings.at("/targets/0/effort_mapping/*").isNull())
                .isTrue();
        var removed = gateway.post(
                endpoint,
                bearer,
                """
                {"model":"mixed","input":"Rate limit primary.","reasoning":{"effort":"medium"}}
                """);
        assertThat(removed.statusCode()).as(removed.body()).isEqualTo(200);
        assertThat(fixture.calls.remove().body().at("/reasoning/effort").textValue())
                .isEqualTo("max");
        assertThat(fixture.calls.remove().body().has("reasoning_effort")).isFalse();
        var defaulted = gateway.post(
                endpoint,
                bearer,
                """
                {"model":"mixed","input":"Rate limit primary.","reasoning":{"effort":null}}
                """);
        assertThat(defaulted.statusCode()).as(defaulted.body()).isEqualTo(200);
        assertThat(fixture.calls.remove().body().at("/reasoning/effort").textValue())
                .isEqualTo("medium");
        assertThat(fixture.calls.remove().body().path("reasoning_effort").textValue())
                .isEqualTo("low");
        assertThat(fixture.calls).isEmpty();

        // Both requests use the selected target's versioned policy, including after fallback.
        edit.put("version", 7)
                .put("primary_responses_surface", "bridge")
                .put("primary_mid_conversation_system", "invalid");
        target.put("responses_surface", "bridge").put("mid_conversation_system", "as_user");
        assertThat(manage(router, "PUT", policy, session, edit.toString()).status())
                .isEqualTo(400);
        edit.put("primary_mid_conversation_system", "preserve");
        assertThat(manage(router, "PUT", policy, session, edit.toString()).status())
                .isEqualTo(200);
        assertThat(manage(router, "PUT", policy, session, edit.toString()).status())
                .isEqualTo(409);
        var instructionConfig =
                JSON.readTree(manage(router, "GET", policy, session, "").body());
        assertThat(instructionConfig.path("primary_mid_conversation_system").asText())
                .isEqualTo("preserve");
        assertThat(instructionConfig.at("/targets/0/mid_conversation_system").asText())
                .isEqualTo("as_user");
        for (boolean streaming : List.of(false, true)) {
            String history =
                    """
                    {"model":"mixed","stream":%s,"input":[
                      {"role":"user","content":"Rate limit primary."},
                      {"role":"assistant","content":"answer"},
                      {"role":"developer","content":"later instruction"},
                      {"role":"user","content":"continue"}]}
                    """
                            .formatted(streaming);
            var selected = gateway.post(endpoint, bearer, history);
            assertThat(selected.statusCode()).as(selected.body()).isEqualTo(200);
            var firstAttempt = fixture.calls.remove().body();
            var fallbackAttempt = fixture.calls.remove().body();
            assertThat(firstAttempt.at("/messages/2/role").asText()).isEqualTo("developer");
            assertThat(fallbackAttempt.at("/messages/2/role").asText()).isEqualTo("user");
            assertThat(fallbackAttempt.at("/messages/2/content").asText())
                    .contains("application instruction")
                    .endsWith("later instruction");
            assertThat(fixture.calls).isEmpty();

            String grouped =
                    """
                    {"model":"mixed","stream":%s,"input":[
                     {"role":"developer","content":"Initial instruction"},
                     {"role":"user","content":"Rate limit primary."},
                     {"type":"function_call","call_id":"a","name":"lookup","arguments":"{}"},
                     {"type":"function_call","call_id":"b","name":"lookup","arguments":"{}"},
                     {"type":"function_call_output","call_id":"b","output":"second"},
                     {"role":"system","content":"after the group"},
                     {"role":"developer","content":"again"},
                     {"type":"function_call_output","call_id":"a","output":"first"},
                     {"role":"user","content":"continue"}]}
                    """
                            .formatted(streaming);
            var ordered = gateway.post(endpoint, bearer, grouped);
            assertThat(ordered.statusCode()).as(ordered.body()).isEqualTo(200);
            if (streaming) assertStreamReply(ordered.body(), "mixed");
            else assertReply(JSON.readTree(ordered.body()), "mixed");

            var primary = fixture.calls.remove().body().path("messages");
            var backup = fixture.calls.remove().body().path("messages");
            for (var turns : List.of(primary, backup)) {
                assertThat(turns.size()).isEqualTo(8);
                assertThat(turns.at("/2/tool_calls/0/id").textValue()).isEqualTo("a");
                assertThat(turns.at("/2/tool_calls/1/id").textValue()).isEqualTo("b");
                assertThat(turns.at("/3/tool_call_id").textValue()).isEqualTo("b");
                assertThat(turns.at("/4/tool_call_id").textValue()).isEqualTo("a");
                assertThat(turns.at("/7/content").textValue()).isEqualTo("continue");
            }
            assertThat(primary.at("/0/role").textValue()).isEqualTo("developer");
            assertThat(backup.at("/0/role").textValue()).isEqualTo("system");
            assertThat(primary.at("/5/role").textValue()).isEqualTo("system");
            assertThat(primary.at("/6/role").textValue()).isEqualTo("developer");

            for (int index : List.of(5, 6)) {
                assertThat(backup.path(index).path("role").textValue()).isEqualTo("user");
                assertThat(backup.path(index).path("content").textValue())
                        .contains("application instruction")
                        .endsWith(primary.path(index).path("content").textValue());
            }
            assertThat(fixture.calls).isEmpty();

            var unpaired = gateway.post(
                    endpoint,
                    bearer,
                    grouped.replace("\"call_id\":\"a\",\"output\"", "\"call_id\":\"missing\",\"output\""));
            assertThat(unpaired.statusCode()).as(unpaired.body()).isEqualTo(400);
            assertThat(fixture.calls).isEmpty();
        }
        assertThat(gateway.post(endpoint, "Bearer invalid-token", INPUT.formatted("mixed", false))
                        .statusCode())
                .isEqualTo(401);
        assertThat(fixture.calls).isEmpty();
        deny.set(true);
        try {
            assertThat(gateway.post(endpoint, bearer, INPUT.formatted("mixed", false))
                            .statusCode())
                    .isEqualTo(200);
            assertThat(fixture.calls.remove().authorization()).isEqualTo("Bearer native-key");
            assertThat(fixture.calls).isEmpty();
        } finally {
            deny.set(false);
        }
    }

    private static void verifyAnthropicEffort(
            NettyHttp1TestServer gateway,
            String bearer,
            Router router,
            String session,
            String team,
            LlmRegistry.Model claude,
            Fixture fixture)
            throws Exception {
        String policy = "/teams/" + team + "/llm/models/" + claude.id() + "/fallbacks";
        assertThat(manage(
                                router,
                                "PUT",
                                policy,
                                session,
                                "{\"version\":0,\"targets\":[],\"primary_effort_mapping\":{\"high\":\"max\"}}")
                        .status())
                .isEqualTo(200);
        String fields =
                """
                "model":"effort-claude","messages":[{"role":"user","content":"Hello"}],
                "output_config":{"effort":"high"}
                """;
        var stable = gateway.post("/v1/messages", bearer, "{" + fields + ",\"max_tokens\":32}");
        assertThat(stable.statusCode()).isEqualTo(400);
        assertThat(fixture.calls).isEmpty();
        var messages = gateway.post("/v1/messages?beta=true", bearer, "{" + fields + ",\"max_tokens\":32}");
        assertThat(messages.statusCode()).as(messages.body()).isEqualTo(200);
        var messageCall = fixture.calls.remove();
        assertThat(messageCall.path()).isEqualTo("/claude/messages?beta=true");
        assertThat(messageCall.body().at("/output_config/effort").textValue()).isEqualTo("max");
        var count = gateway.post("/v1/messages/count_tokens?beta=true", bearer, "{" + fields + "}");
        assertThat(count.statusCode()).as(count.body()).isEqualTo(200);
        var countCall = fixture.calls.remove();
        assertThat(countCall.path()).isEqualTo("/claude/messages/count_tokens?beta=true");
        assertThat(countCall.body().at("/output_config/effort").textValue()).isEqualTo("max");
        assertThat(fixture.calls).isEmpty();
    }

    private static GatewayResponse manage(Router router, String method, String path, String jwt, String body)
            throws Exception {
        var match = router.lookup(method, path);
        var request = new GatewayRequest(
                        method,
                        path,
                        null,
                        Map.of("authorization", List.of("Bearer " + jwt), "content-type", List.of("application/json")),
                        bytes(body),
                        null)
                .withPathParams(match.pathParams());
        return match.handler().handle(request);
    }

    private static void verifyInlineImages(NettyHttp1TestServer gateway, String bearer, String route, Fixture fixture)
            throws Exception {
        var data = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVQIHWP4z8DwHwAFgAI/ScLttAAAAABJRU5ErkJggg==";
        var image = "data:image/png;base64," + data;
        var request =
                """
                {"model":"%s","input":[{"role":"user","content":[
                  {"type":"input_text","text":"Describe this."},
                  {"type":"input_image","image_url":"%s","detail":"low"}]}]}
                """;
        var nativeResult = gateway.post(route, bearer, request.formatted("mixed", image));
        assertThat(nativeResult.statusCode()).as(nativeResult.body()).isEqualTo(200);
        var nativeCall = fixture.calls.remove();
        assertThat(nativeCall.path()).isEqualTo("/native/responses");
        assertThat(nativeCall.body().at("/input/0/content/1/image_url").textValue())
                .isEqualTo(image);

        var retry = (ObjectNode)
                JSON.readTree(request.formatted("mixed", image).replace("Describe this.", "Rate limit primary."));
        for (boolean streaming : List.of(false, true)) {
            var fallback =
                    gateway.post(route, bearer, retry.put("stream", streaming).toString());
            assertThat(fallback.statusCode()).as(fallback.body()).isEqualTo(200);
            if (streaming) assertStreamReply(fallback.body(), "mixed");
            else assertReply(JSON.readTree(fallback.body()), "mixed");

            var primary = fixture.calls.remove();
            assertThat(primary.path()).isEqualTo("/native/responses");
            assertThat(primary.authorization()).isEqualTo("Bearer native-key");
            assertThat(primary.key()).isNull();
            assertThat(primary.body().path("model").textValue()).isEqualTo("native-deployment");
            assertThat(primary.body().path("stream").asBoolean(false)).isEqualTo(streaming);
            assertThat(primary.body().path("input")).isEqualTo(retry.path("input"));
            assertThat(primary.body().has("messages")).isFalse();

            var bridge = fixture.calls.remove();
            assertThat(bridge.path())
                    .isEqualTo("/openai/deployments/deployment/chat/completions?api-version=2024-10-21");
            assertThat(bridge.authorization()).isNull();
            assertThat(bridge.key()).isEqualTo("fixture-key");
            assertThat(bridge.body().path("model").textValue()).isEqualTo("deployment");
            assertThat(bridge.body().path("stream").asBoolean(false)).isEqualTo(streaming);
            assertThat(bridge.body().has("input")).isFalse();
            assertThat(bridge.body().at("/messages/0/content/0/text").textValue())
                    .isEqualTo("Rate limit primary.");
            assertThat(bridge.body().at("/messages/0/content/1/type").textValue())
                    .isEqualTo("image_url");
            assertThat(bridge.body().at("/messages/0/content/1/image_url"))
                    .isEqualTo(JSON.createObjectNode().put("url", image).put("detail", "low"));
            assertThat(fixture.calls).isEmpty();
        }

        var azure = gateway.post(route, bearer, request.formatted("azure", image));
        assertThat(azure.statusCode()).as(azure.body()).isEqualTo(200);
        var upstream = fixture.calls.remove();
        assertThat(upstream.path()).startsWith("/openai/deployments/");
        assertThat(upstream.body().at("/messages/0/content/1/image_url/url").textValue())
                .isEqualTo(image);
        assertThat(upstream.body().at("/messages/0/content/1/image_url/detail").textValue())
                .isEqualTo("low");

        var bedrock = gateway.post(route, bearer, request.formatted("bedrock", image));
        assertThat(bedrock.statusCode()).as(bedrock.body()).isEqualTo(200);
        assertThat(fixture.calls
                        .remove()
                        .body()
                        .at("/messages/0/content/1/image/source/bytes")
                        .textValue())
                .isEqualTo(data);

        for (String invalid : List.of("data:image/png;base64,!!==", "https://localhost/private.png")) {
            assertThat(gateway.post(route, bearer, request.formatted("azure", invalid))
                            .statusCode())
                    .isEqualTo(400);
        }
        assertThat(gateway.post(route, bearer, request.formatted("vertex-text", image))
                        .statusCode())
                .isEqualTo(400);
        assertThat(fixture.calls).isEmpty();
    }

    private static void assertStreamReply(String body, String alias) {
        assertThat(body).contains("event: response.output_text.delta", ANSWER).doesNotContain("event: error", "[DONE]");
        var terminal =
                body.lines().filter(line -> line.startsWith("data: ")).toList().getLast();
        var event = JSON.readTree(terminal.substring(6));
        assertThat(event.path("type").textValue()).isEqualTo("response.completed");
        assertReply(event.path("response"), alias);
    }

    private static void assertReply(JsonNode body, String alias) {
        assertThat(body.path("object").textValue()).isEqualTo("response");
        assertThat(body.path("model").textValue()).isEqualTo(alias);
        assertThat(body.path("status").textValue()).isEqualTo("completed");
        assertThat(body.at("/output/0/content/0/text").textValue()).isEqualTo(ANSWER);
        assertThat(body.at("/usage/total_tokens").intValue()).isEqualTo(5);
    }

    private static void verifyInlineAudioAndPdf(
            NettyHttp1TestServer gateway, String bearer, String route, Fixture fixture) throws Exception {
        String inlinePdf =
                "data:application/pdf;base64," + Base64.getEncoder().encodeToString(bytes("%PDF-1.7\n%%EOF"));
        var pdf = JSON.createObjectNode()
                .put("type", "input_file")
                .put("filename", "notes.pdf")
                .put("file_data", inlinePdf);
        var pdfDetail = pdf.deepCopy().put("detail", "high");
        for (boolean stream : List.of(false, true)) {
            var response = gateway.post(route, bearer, mediaRequest("bedrock-pdf", stream, pdf));
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            if (stream)
                assertThat(response.body())
                        .contains("event: response.completed", ANSWER)
                        .doesNotContain("event: error");
            else assertReply(JSON.readTree(response.body()), "bedrock-pdf");
            var call = fixture.calls.remove();
            assertThat(call.path()).endsWith(stream ? "/converse-stream" : "/converse");
            assertThat(call.authorization()).startsWith("AWS4-HMAC-SHA256 ");
            var blocks = call.body().at("/messages/2/content");
            assertThat(blocks.size()).isEqualTo(2);
            assertThat(blocks.at("/0/text").textValue()).isEqualTo("Describe this.");
            assertThat(blocks.at("/1/document/source/bytes").textValue())
                    .isEqualTo(inlinePdf.substring(inlinePdf.indexOf(',') + 1));
            assertThat(call.body().toString()).doesNotContain("notes.pdf", "citations", "file_id");
        }
        var tooMany = (ObjectNode) JSON.readTree(mediaRequest("bedrock-pdf", false, pdf, pdf, pdf, pdf, pdf));
        tooMany.withArray("input")
                .addObject()
                .put("role", "user")
                .putArray("content")
                .add(pdf);
        assertThat(gateway.post(route, bearer, tooMany.toString()).statusCode()).isEqualTo(400);
        assertThat(fixture.calls).isEmpty();
        var nativeResponse = gateway.post(route, bearer, mediaRequest("native-pdf", false, pdfDetail));
        assertThat(nativeResponse.statusCode()).as(nativeResponse.body()).isEqualTo(200);
        var nativeCall = fixture.calls.remove();
        assertThat(nativeCall.path()).isEqualTo("/native/responses");
        assertThat(nativeCall.body().at("/input/2/content/1")).isEqualTo(pdfDetail);

        var bridged = gateway.post(route, bearer, mediaRequest("chat-pdf", true, pdf));
        assertThat(bridged.statusCode()).as(bridged.body()).isEqualTo(200);
        assertThat(bridged.body()).contains("event: response.completed", ANSWER);
        var file = fixture.calls.remove();
        assertThat(file.path()).isEqualTo("/native/chat/completions");
        assertThat(file.body().at("/messages/2/content/1/type").textValue()).isEqualTo("file");
        assertThat(file.body().at("/messages/2/content/1/file"))
                .isEqualTo(JSON.createObjectNode().put("filename", "notes.pdf").put("file_data", inlinePdf));

        var wav = JSON.createObjectNode().put("type", "input_audio");
        wav.putObject("input_audio").put("data", "UklGRiQAAABXQVZF").put("format", "wav");
        var audio = gateway.post(route, bearer, mediaRequest("auto-audio", false, wav));
        assertThat(audio.statusCode()).as(audio.body()).isEqualTo(200);
        var audioCall = fixture.calls.remove();
        assertThat(audioCall.path()).isEqualTo("/native/chat/completions");
        assertThat(audioCall.body().at("/messages/2/content/1")).isEqualTo(wav);
        assertThat(audioCall.body().path("modalities"))
                .isEqualTo(JSON.createArrayNode().add("text"));

        var mp3 = JSON.createObjectNode()
                .put("type", "input_audio")
                .put("data", "SUQzBAAAAAAA")
                .put("format", "mp3");
        var azure = gateway.post(route, bearer, mediaRequest("azure-audio", true, mp3));
        assertThat(azure.statusCode()).as(azure.body()).isEqualTo(200);
        assertThat(azure.body()).contains("event: response.completed");
        var azureCall = fixture.calls.remove();
        assertThat(azureCall.path()).isEqualTo("/openai/v1/chat/completions");
        assertThat(azureCall.key()).isEqualTo("fixture-key");
        assertThat(azureCall.body().at("/messages/2/content/1/input_audio"))
                .isEqualTo(JSON.createObjectNode().put("data", "SUQzBAAAAAAA").put("format", "mp3"));

        for (var invalid : List.of(
                pdf.deepCopy().put("file_url", fixture.origin + "/should-not-fetch"),
                pdf.deepCopy().put("file_id", "file-foreign"),
                pdf.deepCopy().put("filename", "../unsafe.pdf"),
                pdf.deepCopy().put("detail", "original"),
                pdf.deepCopy().put("file_data", "data:application/pdf;base64,bad%"),
                pdf.deepCopy().put("file_data", "data:application/pdf;base64,SGVsbG8="),
                pdf.deepCopy().put("file_data", inlinePdf.replace("application/pdf", "text/plain")))) {
            assertThat(gateway.post(route, bearer, mediaRequest("native-pdf", false, invalid))
                            .statusCode())
                    .isEqualTo(400);
        }
        for (String alias : List.of("native-audio", "bedrock", "vertex", "azure", "dated-audio")) {
            assertThat(gateway.post(route, bearer, mediaRequest(alias, false, wav))
                            .statusCode())
                    .as(alias)
                    .isEqualTo(400);
        }
        for (String alias : List.of("bedrock", "vertex", "azure", "mixed")) {
            assertThat(gateway.post(route, bearer, mediaRequest(alias, false, pdf))
                            .statusCode())
                    .as(alias)
                    .isEqualTo(400);
        }
        for (var invalid :
                List.of(mp3.deepCopy().put("data", "unsafe!"), mp3.deepCopy().put("format", "ogg"))) {
            assertThat(gateway.post(route, bearer, mediaRequest("auto-audio", false, invalid))
                            .statusCode())
                    .isEqualTo(400);
        }
        assertThat(gateway.post(route, bearer, mediaRequest("chat-pdf", false, pdfDetail))
                        .statusCode())
                .isEqualTo(400);
        assertThat(gateway.post(route, bearer, mediaRequest("auto-audio", false, wav, pdf))
                        .statusCode())
                .isEqualTo(400);
        assertThat(gateway.post(
                                route,
                                bearer,
                                mediaRequest(
                                        "chat-pdf",
                                        false,
                                        java.util.Collections.nCopies(17, pdf).toArray(ObjectNode[]::new)))
                        .statusCode())
                .isEqualTo(400);
        assertThat(fixture.calls).isEmpty();
    }

    private static String mediaRequest(String alias, boolean stream, ObjectNode... parts) {
        var body = JSON.createObjectNode().put("model", alias).put("stream", stream);
        var items = body.putArray("input");
        items.addObject().put("role", "user").put("content", "Earlier context.");
        items.addObject().put("role", "assistant").put("content", "Earlier answer.");
        var content = items.addObject().put("role", "user").putArray("content");
        content.addObject().put("type", "input_text").put("text", "Describe this.");
        for (var part : parts) content.add(part);
        return body.toString();
    }

    private static void assertRequest(Call call, String provider, boolean streaming) {
        switch (provider) {
            case "azure" -> {
                assertThat(call.path())
                        .isEqualTo("/openai/deployments/deployment/chat/completions?api-version=2024-10-21");
                assertThat(call.key()).isEqualTo("fixture-key");
                assertThat(call.body().path("model").textValue()).isEqualTo("deployment");
                assertThat(call.body().at("/tools/0/function/name").textValue()).isEqualTo("lookup");
            }
            case "bedrock" -> {
                assertThat(call.path()).endsWith(streaming ? "/converse-stream" : "/converse");
                assertThat(call.authorization()).startsWith("AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/");
                assertThat(call.body().at("/inferenceConfig/maxTokens").intValue())
                        .isEqualTo(32);
                assertThat(call.body().at("/toolConfig/tools/0/toolSpec/name").textValue())
                        .isEqualTo("lookup");
            }
            case "vertex" -> {
                assertThat(call.path()).endsWith(streaming ? ":streamGenerateContent?alt=sse" : ":generateContent");
                assertThat(call.authorization()).isEqualTo("Bearer fixture-token");
                assertThat(call.body().at("/generationConfig/maxOutputTokens").intValue())
                        .isEqualTo(32);
                assertThat(call.body()
                                .at("/tools/0/functionDeclarations/0/name")
                                .textValue())
                        .isEqualTo("lookup");
            }
            default -> throw new AssertionError(provider);
        }
    }

    private static LlmRegistry.Model model(
            JdbcLlmRegistry registry,
            String team,
            String name,
            String adapter,
            String base,
            String model,
            String secret)
            throws Exception {
        var provider = new LlmRegistry.Provider(UUID.randomUUID().toString(), team, name, base, adapter, true, true, 0);
        registry.createProvider(provider, secret);
        return saveModel(registry, team, name, provider.id(), model);
    }

    private static LlmRegistry.Model saveModel(
            JdbcLlmRegistry registry, String team, String name, String provider, String model) throws Exception {
        return saveModel(registry, team, name, provider, model, LlmRegistry.Capability.RESPONSES_BRIDGE);
    }

    private static LlmRegistry.Model saveModel(
            JdbcLlmRegistry registry,
            String team,
            String name,
            String provider,
            String model,
            LlmRegistry.Capability capability)
            throws Exception {
        var configured =
                new LlmRegistry.Model(UUID.randomUUID().toString(), team, name, provider, model, true, 0, capability);
        registry.createModel(configured);
        return configured;
    }

    private record Call(String path, String authorization, String key, JsonNode body) {}

    private static final class Fixture implements AutoCloseable {
        private final HttpServer server;
        private final String origin;
        private final byte[] bedrockStream;
        private final BlockingQueue<Call> calls = new LinkedBlockingQueue<>();
        private final AtomicReference<Runnable> beforeNativeRejection = new AtomicReference<>();

        Fixture() throws IOException {
            bedrockStream = bedrockStream();
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.start();
            origin = "http://127.0.0.1:" + server.getAddress().getPort();
        }

        String vertexSecret() throws Exception {
            var rsa = KeyPairGenerator.getInstance("RSA");
            rsa.initialize(2048);
            String encoded = Base64.getMimeEncoder(64, bytes("\n"))
                    .encodeToString(rsa.generateKeyPair().getPrivate().getEncoded());
            return JSON.createObjectNode()
                    .put("type", "service_account")
                    .put("client_email", "fixture@test.iam.gserviceaccount.com")
                    .put("private_key", "-----BEGIN PRIVATE KEY-----\n" + encoded + "\n-----END PRIVATE KEY-----\n")
                    .put("private_key_id", "fixture-key")
                    .put("token_uri", origin + "/token")
                    .toString();
        }

        private void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                String path = exchange.getRequestURI().toString();
                if ("/token".equals(path)) {
                    respond(
                            exchange,
                            "application/json",
                            bytes("{\"access_token\":\"fixture-token\",\"token_type\":\"Bearer\",\"expires_in\":120}"));
                    return;
                }
                var headers = exchange.getRequestHeaders();
                var body = JSON.readTree(exchange.getRequestBody().readAllBytes());
                calls.add(new Call(path, headers.getFirst("Authorization"), headers.getFirst("api-key"), body));
                if (path.equals("/native/responses") || path.equals("/alternate/responses")) {
                    if (path.equals("/native/responses")
                            && ("Rate limit primary.".equals(body.path("input").stringValue(null))
                                    || "Rate limit primary."
                                            .equals(body.at("/input/0/content/0/text")
                                                    .stringValue(null)))) {
                        var before = beforeNativeRejection.getAndSet(null);
                        if (before != null) before.run();
                        exchange.sendResponseHeaders(429, -1);
                    } else {
                        respond(exchange, "application/json", bytes(NATIVE_REPLY));
                    }
                } else if (path.equals("/native/chat/completions") || path.equals("/alternate/chat/completions")) {
                    if (path.equals("/native/chat/completions")
                            && body.path("messages").toString().contains("Rate limit primary.")) {
                        exchange.sendResponseHeaders(429, -1);
                    } else {
                        boolean stream = body.path("stream").asBoolean(false);
                        respond(
                                exchange,
                                stream ? "text/event-stream" : "application/json",
                                bytes(stream ? CHAT_STREAM : AZURE_REPLY));
                    }
                } else if (path.equals("/claude/messages?beta=true")) {
                    respond(
                            exchange,
                            "application/json",
                            bytes(
                                    """
                            {"id":"msg_fixture","type":"message","role":"assistant","model":"claude-opus-4-6",
                             "content":[{"type":"text","text":"Hello"}],"stop_reason":"end_turn",
                             "usage":{"input_tokens":2,"output_tokens":1}}
                            """));
                } else if (path.equals("/claude/messages/count_tokens?beta=true")) {
                    respond(exchange, "application/json", bytes("{\"input_tokens\":2}"));
                } else if (path.startsWith("/openai/")) {
                    boolean stream = body.path("stream").asBoolean(false);
                    respond(
                            exchange,
                            stream ? "text/event-stream" : "application/json",
                            bytes(stream ? AZURE_STREAM : AZURE_REPLY));
                } else if (path.endsWith(":streamGenerateContent?alt=sse")) {
                    respond(exchange, "text/event-stream", bytes(VERTEX_STREAM));
                } else if (path.endsWith(":generateContent")) {
                    respond(exchange, "application/json", bytes(VERTEX_REPLY));
                } else if (path.endsWith("/converse-stream")) {
                    respond(exchange, BedrockEventStream.CONTENT_TYPE, bedrockStream);
                } else if (path.endsWith("/converse")) {
                    respond(exchange, "application/json", bytes(BEDROCK_REPLY));
                } else exchange.sendResponseHeaders(404, -1);
            }
        }

        private static void respond(HttpExchange exchange, String type, byte[] body) throws IOException {
            exchange.getResponseHeaders().set("Content-Type", type);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    private static byte[] bedrockStream() throws IOException {
        var data = new ByteArrayOutputStream();
        var events = List.of(
                Map.entry("messageStart", "{\"role\":\"assistant\"}"),
                Map.entry("contentBlockDelta", "{\"contentBlockIndex\":0,\"delta\":{\"text\":\"The cloud reply.\"}}"),
                Map.entry("contentBlockStop", "{\"contentBlockIndex\":0}"),
                Map.entry("messageStop", "{\"stopReason\":\"end_turn\"}"),
                Map.entry("metadata", "{\"usage\":{\"inputTokens\":3,\"outputTokens\":2,\"totalTokens\":5}}"));
        for (var event : events) {
            var headerBytes = new ByteArrayOutputStream();
            try (var headers = new DataOutputStream(headerBytes)) {
                header(headers, ":message-type", "event");
                header(headers, ":event-type", event.getKey());
                header(headers, ":content-type", "application/json");
            }
            byte[] payload = bytes(event.getValue());
            var frame = ByteBuffer.allocate(16 + headerBytes.size() + payload.length);
            frame.putInt(frame.capacity()).putInt(headerBytes.size());
            frame.putInt(checksum(frame));
            frame.put(headerBytes.toByteArray()).put(payload);
            frame.putInt(checksum(frame));
            data.writeBytes(frame.array());
        }
        return data.toByteArray();
    }

    private static void header(DataOutputStream out, String name, String value) throws IOException {
        out.writeByte(name.length());
        out.writeBytes(name);
        out.writeByte(7);
        out.writeShort(value.length());
        out.writeBytes(value);
    }

    private static int checksum(ByteBuffer event) {
        var crc = new CRC32();
        crc.update(event.array(), 0, event.position());
        return (int) crc.getValue();
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
