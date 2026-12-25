package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.routing.GatewayBodyStream;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.GatewayStreamSink;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static icu.funkye.clever.llm.LlmChatGuardrails.Action.BLOCK;
import static icu.funkye.clever.llm.LlmChatGuardrails.Action.REDACT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.BOTH;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.INPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.OUTPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode.ENFORCE;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode.MONITOR;
import static icu.funkye.clever.llm.LlmChatGuardrails.Outcome.ERROR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmExternalChatInspectorTest {
    private static final String CREDENTIAL = "presidio-private-key";
    private static final RequestAbortSignal ABORT = RequestAbortSignal.NONE;
    private static final String DETECTED =
            """
            [{"entity_type":"EMAIL_ADDRESS","score":1.0,"start":2,"end":8}]
            """;

    private static LlmExternalChatInspector.Config moderationPolicy() {
        return LlmExternalChatInspector.Config.parse(OpenAiChatJson.JSON
                .createObjectNode()
                .put("backend", "openai_moderation")
                .put("direction", "input")
                .put("mode", "enforce")
                .put("action", "block")
                .put("input_messages", "latest_turn")
                .put("timeout_ms", 1500)
                .put("fail_open", true));
    }

    @Test
    void lakeraProjectIsOptionalStrictAndCaseSensitive() {
        var value = moderationPolicy().toJson().put("backend", "lakera");
        var legacy = LlmExternalChatInspector.Config.parse(value);
        assertThat(legacy.credentialScope()).isEqualTo("https://api.lakera.ai/v2/guard");
        var moderation = moderationPolicy();
        assertThatThrownBy(() -> new LlmExternalChatInspector.Config(
                        moderation.endpoint(),
                        INPUT,
                        ENFORCE,
                        BLOCK,
                        null,
                        List.of(),
                        500,
                        moderation.inputMessages(),
                        moderation.backend(),
                        false,
                        false,
                        "project-A"))
                .isInstanceOf(IllegalArgumentException.class);
        for (String project : List.of("project-A", "project-case_B-9", "project-" + "X".repeat(120))) {
            var wire = value.deepCopy().put("project_id", project);
            var config = LlmExternalChatInspector.Config.parse(wire);
            assertThat(config.toJson()).isEqualTo(wire);
            assertThat(config.endpoint()).isEqualTo("https://api.lakera.ai/v2/guard");
            assertThat(config).isNotEqualTo(legacy);
            assertThat(config.credentialScope())
                    .isNotEqualTo(legacy.credentialScope())
                    .contains(project);
        }
        assertThat(LlmExternalChatInspector.Config.parse(value).toJson().has("project_id"))
                .isFalse();
        for (String project : List.of(
                "",
                "project-",
                "Project-a",
                "project-a ",
                " project-a",
                "project-a\n",
                "project-ü",
                "project-../x",
                "project-a:b",
                "project-" + "a".repeat(121))) {
            assertThatThrownBy(() -> LlmExternalChatInspector.Config.parse(
                            value.deepCopy().put("project_id", project)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        var arrayProject = value.deepCopy();
        arrayProject.putArray("project_id").add("project-X");
        var objectProject = value.deepCopy();
        objectProject.putObject("project_id").put("id", "project-X");
        for (var invalid : List.of(
                value.deepCopy().putNull("project_id"),
                value.deepCopy().put("project_id", true),
                value.deepCopy().put("project_id", 123),
                arrayProject,
                objectProject,
                moderationPolicy().toJson().put("project_id", "project-a"))) {
            assertThatThrownBy(() -> LlmExternalChatInspector.Config.parse(invalid))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void lakeraUsesOnlyItsFixedInputPolicyAndOwnCredential() {
        var value = moderationPolicy().toJson().put("backend", "lakera");
        value.remove("fail_open");
        var config = LlmExternalChatInspector.Config.parse(value);
        assertThat(config.endpoint()).isEqualTo("https://api.lakera.ai/v2/guard");
        assertThat(config.requiresCredential()).isTrue();
        assertThat(config.failOpen()).isFalse();
        assertThat(config.toJson()).isEqualTo(value.deepCopy().put("fail_open", false));
        assertThat(LlmExternalChatInspector.Config.parse(config.toJson())).isEqualTo(config);
        assertThatThrownBy(() -> new LlmRegistry.ChatPolicy(0, null, 60, config, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        for (var invalid : List.of(
                value.deepCopy().put("backend", "presidio"),
                value.deepCopy().put("backend", "LAKERA"),
                value.deepCopy().put("direction", "output"),
                value.deepCopy().put("action", "redact"),
                value.deepCopy().put("project_id", "other"),
                value.deepCopy().put("endpoint", "https://example.invalid/v2/guard"),
                value.deepCopy().put("credential", CREDENTIAL),
                value.deepCopy().put("fail_open", "false"),
                value.deepCopy().put("timeout_ms", 2001))) {
            assertThatThrownBy(() -> LlmExternalChatInspector.Config.parse(invalid))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining(CREDENTIAL);
        }
    }

    @Test
    void lakeraKeepsOutputFailurePolicyIndependent() {
        var both = moderationPolicy().toJson().put("backend", "lakera").put("direction", "both");
        var config = LlmExternalChatInspector.Config.parse(both);
        assertThat(config.toJson()).isEqualTo(both.deepCopy().put("output_fail_open", false));
        assertThat(config.applies(INPUT)).isTrue();
        assertThat(config.applies(OUTPUT)).isTrue();
        var output = both.deepCopy().put("direction", "output").put("output_fail_open", true);
        output.remove("input_messages");
        output.remove("fail_open");
        var out = LlmExternalChatInspector.Config.parse(output);
        assertThat(out.toJson()).isEqualTo(output);
        assertThat(out.applies(INPUT)).isFalse();
        assertThat(out.applies(OUTPUT)).isTrue();
        // Programmatic construction must enforce the same constraints as the management parser.
        for (var input : List.of(
                moderationPolicy(),
                LlmExternalChatInspector.Config.parse(
                        moderationPolicy().toJson().put("backend", "lakera")))) {
            assertThatThrownBy(() -> new LlmExternalChatInspector.Config(
                            input.endpoint(),
                            INPUT,
                            ENFORCE,
                            BLOCK,
                            null,
                            List.of(),
                            500,
                            input.inputMessages(),
                            input.backend(),
                            false,
                            true))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (boolean inputBypass : List.of(false, true)) {
            assertThatThrownBy(() -> new LlmExternalChatInspector.Config(
                            out.endpoint(),
                            OUTPUT,
                            ENFORCE,
                            BLOCK,
                            null,
                            List.of(),
                            500,
                            inputBypass ? out.inputMessages() : config.inputMessages(),
                            out.backend(),
                            inputBypass))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (var bad : List.of(
                output.deepCopy().put("fail_open", true),
                output.deepCopy().put("input_messages", "latest_turn"),
                output.deepCopy().put("action", "redact"),
                output.deepCopy().putNull("output_fail_open"),
                both.deepCopy().put("output_fail_open", "true"),
                output.deepCopy().put("direction", "input"),
                moderationPolicy().toJson().put("output_fail_open", false),
                moderationPolicy().toJson().put("direction", "both"))) {
            assertThatThrownBy(() -> LlmExternalChatInspector.Config.parse(bad))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void lakeraChecksAssistantTextAcrossFramesBeforeEnforcementAndAtMonitorCompletion() throws Exception {
        var requests = new CopyOnWriteArrayList<JsonNode>();
        var reply = new java.util.concurrent.atomic.AtomicReference<>("{\"flagged\":true}");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v2/guard", exchange -> {
            try (exchange) {
                requests.add(OpenAiChatJson.object(exchange.getRequestBody().readAllBytes()));
                respond(exchange, 200, reply.get());
            }
        });
        server.start();
        try (var transport = new ApacheLlmTransport(1, Duration.ofSeconds(2))) {
            var events = new CopyOnWriteArrayList<LlmChatGuardrails.Event>();
            var engine = new LlmChatGuardrails(
                    new LlmExternalChatInspector(
                            transport,
                            new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                            java.net.URI.create("https://api.openai.com/v1/moderations"),
                            java.net.URI.create(
                                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v2/guard")),
                    events::add);
            var both = moderationPolicy().toJson().put("backend", "lakera").put("direction", "both");
            for (var mode : List.of("enforce", "monitor")) {
                var config = LlmExternalChatInspector.Config.parse(both.put("mode", mode));
                var downstream = new Sink();
                var result = engine.inspectOutput(
                        null,
                        config,
                        CREDENTIAL,
                        stream(sink -> {
                            sink.write(chunk("跨帧 sec", false));
                            sink.write(chunk("ret", true));
                            assertThat(downstream.frames).hasSize(mode.equals("enforce") ? 0 : 2);
                            assertThat(requests).isEmpty();
                            sink.write(OpenAiStreamChunks.DONE);
                        }),
                        false,
                        deadline(),
                        ABORT);
                result.response().stream().produce(downstream);
                assertThat(requests)
                        .containsExactly(OpenAiChatJson.JSON.readTree(
                                "{\"messages\":[{\"role\":\"assistant\",\"content\":\"跨帧 secret\"}]}"));
                requests.clear();
                if (mode.equals("enforce")) {
                    assertThat(downstream.frames)
                            .singleElement()
                            .asString()
                            .contains("guardrail_blocked")
                            .doesNotContain("跨帧", "sec", "ret", CREDENTIAL, "[DONE]");
                } else {
                    assertThat(downstream.frames).hasSize(3);
                    assertThat(delta(downstream.frames.getFirst())).isEqualTo("跨帧 sec");
                    assertThat(delta(downstream.frames.get(1))).isEqualTo("ret");
                }
                assertThat(events.getLast())
                        .isEqualTo(new LlmChatGuardrails.Event(OUTPUT, config.mode(), LlmChatGuardrails.Outcome.BLOCK));
            }
            reply.set("{}");
            var closed = LlmExternalChatInspector.Config.parse(both.put("mode", "enforce"));
            assertThat(engine.inspectInput(null, closed, CREDENTIAL, prompt("question"), deadline(), ABORT))
                    .isTrue();
            assertThat(requests.getLast().at("/messages/0/role").asText()).isEqualTo("user");
            assertFailure(
                    () -> engine.inspectOutput(
                            null, closed, CREDENTIAL, completion("answer"), false, deadline(), ABORT),
                    502,
                    "guardrail_unavailable");
            var open = LlmExternalChatInspector.Config.parse(
                    both.put("fail_open", false).put("output_fail_open", true));
            assertFailure(
                    () -> engine.inspectInput(null, open, CREDENTIAL, prompt("question"), deadline(), ABORT),
                    503,
                    "guardrail_unavailable");
            var completion = completion("answer");
            var allowed = engine.inspectOutput(null, open, CREDENTIAL, completion, false, deadline(), ABORT);
            assertThat(allowed.response()).isSameAs(completion);
            assertThat(allowed.reusable()).isFalse();
            assertThat(events.getLast()).isEqualTo(new LlmChatGuardrails.Event(OUTPUT, ENFORCE, ERROR));
            assertFailure(
                    () -> engine.inspectOutput(null, open, CREDENTIAL, completion, false, deadline(), ABORT, () -> {
                        throw new IOException(CREDENTIAL);
                    }),
                    503,
                    "service_unavailable");
            reply.set("{\"flagged\":true}");
            assertFailure(
                    () -> engine.inspectOutput(null, open, CREDENTIAL, completion, false, deadline(), ABORT),
                    422,
                    "guardrail_blocked");
            var monitor = LlmExternalChatInspector.Config.parse(both.put("mode", "monitor"));
            reply.set("{\"flagged\":false}");
            events.clear();
            var observed = new Sink();
            engine
                    .inspectOutput(
                            null,
                            monitor,
                            CREDENTIAL,
                            stream(sink -> {
                                sink.write(chunk("safe", true));
                                sink.write(OpenAiStreamChunks.DONE);
                            }),
                            false,
                            deadline(),
                            ABORT)
                    .response()
                    .stream()
                    .produce(observed);
            assertThat(observed.frames).hasSize(2);
            assertThat(delta(observed.frames.getFirst())).isEqualTo("safe");
            assertThat(requests.getLast().at("/messages/0/content").asText()).isEqualTo("safe");
            assertThat(events).isEmpty();
            var beforeLimit = requests.size();
            var oversized = completion("x".repeat(LlmExternalChatInspector.MAX_TEXT_UNITS + 1));
            assertFailure(
                    () -> engine.inspectOutput(null, open, CREDENTIAL, oversized, false, deadline(), ABORT),
                    502,
                    "guardrail_unavailable");
            assertThat(requests).hasSize(beforeLimit);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void lakeraChecksTheWholeInputOnceAndRejectsAmbiguousVerdicts() throws Exception {
        var inputs = new CopyOnWriteArrayList<JsonNode>();
        var auth = new CopyOnWriteArrayList<List<String>>();
        var reply = new java.util.concurrent.atomic.AtomicReference<>("{\"flagged\":false}");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v2/guard", exchange -> {
            try (exchange) {
                auth.add(exchange.getRequestHeaders().get("Authorization"));
                inputs.add(OpenAiChatJson.object(exchange.getRequestBody().readAllBytes()));
                respond(exchange, 200, reply.get());
            }
        });
        server.start();
        try (var transport = new ApacheLlmTransport(1, Duration.ofSeconds(2))) {
            var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var openAi = java.net.URI.create("https://api.openai.com/v1/moderations");
            var inspector = new LlmExternalChatInspector(
                    transport,
                    targets,
                    openAi,
                    java.net.URI.create(
                            "http://127.0.0.1:" + server.getAddress().getPort() + "/v2/guard"));
            for (var bad : List.of(
                    "https://example.org/v2/guard",
                    "http://localhost/v2/guard",
                    "http://a@127.0.0.1/v2/guard",
                    "http://127.0.0.1/v2/guard?q",
                    "http://127.0.0.1/v2/guard#f",
                    "http://127.0.0.1/v1/moderations")) {
                assertThatThrownBy(() ->
                                new LlmExternalChatInspector(transport, targets, openAi, java.net.URI.create(bad)))
                        .isInstanceOf(IllegalArgumentException.class);
            }
            var config = LlmExternalChatInspector.Config.parse(
                    moderationPolicy().toJson().put("backend", "lakera"));
            var texts = List.of("turn one", "第二轮");
            var checks = new AtomicInteger();
            assertThatThrownBy(() ->
                            inspector.inspect(INPUT, config, null, texts, deadline(), ABORT, checks::incrementAndGet))
                    .isInstanceOf(LlmExternalChatInspector.Unavailable.class);
            assertThatThrownBy(() -> inspector.inspect(
                            INPUT,
                            config,
                            CREDENTIAL,
                            List.of("x".repeat(16383), "y"),
                            deadline(),
                            ABORT,
                            checks::incrementAndGet))
                    .isInstanceOf(LlmExternalChatInspector.Unavailable.class);
            assertThat(checks).hasValue(0);
            assertFailure(
                    () -> inspector.inspect(INPUT, config, CREDENTIAL, texts, deadline(), ABORT, () -> {
                        throw new icu.funkye.clever.auth.AuthenticationException(CREDENTIAL);
                    }),
                    401,
                    "invalid_api_key");
            assertThat(inputs).isEmpty();

            var clean = inspector.inspect(INPUT, config, CREDENTIAL, texts, deadline(), ABORT, checks::incrementAndGet);
            assertThat(clean).hasSize(2).allMatch(java.util.BitSet::isEmpty);
            assertThat(checks).hasValue(2);
            assertThat(auth).containsExactly(List.of("Bearer " + CREDENTIAL));
            assertThat(inputs)
                    .containsExactly(OpenAiChatJson.JSON.readTree(
                            "{\"messages\":[{\"role\":\"user\",\"content\":\"turn one\\n第二轮\"}]}"));
            reply.set("{\"flagged\":true,\"breakdown\":[]}");
            var blocked =
                    inspector.inspect(INPUT, config, "new-key", texts, deadline(), ABORT, checks::incrementAndGet);
            assertThat(blocked).hasSize(2);
            assertThat(blocked.getFirst().cardinality())
                    .isEqualTo(texts.getFirst().length());
            assertThat(blocked.getLast().cardinality())
                    .isEqualTo(texts.getLast().length());
            assertThat(auth.getLast()).containsExactly("Bearer new-key");
            var scoped = LlmExternalChatInspector.Config.parse(config.toJson().put("project_id", "project-West_42"));
            inspector.inspect(INPUT, scoped, "project-key", texts, deadline(), ABORT, () -> {});
            assertThat(inputs.getLast().path("project_id").asText()).isEqualTo("project-West_42");
            assertThat(auth.getLast()).containsExactly("Bearer project-key");
            var history = prompt("private history");
            history.withArray("messages").addObject().put("role", "assistant").put("content", "past");
            history.withArray("messages").addObject().put("role", "system").put("content", "private rule");
            history.withArray("messages").addObject().put("role", "user").put("content", "current");
            reply.set("{\"flagged\":false}");
            assertThat(new LlmChatGuardrails(inspector)
                            .inspectInput(null, config, CREDENTIAL, history, deadline(), ABORT))
                    .isFalse();
            assertThat(inputs.getLast().at("/messages/0/content").textValue()).isEqualTo("current");

            for (var malformed : List.of(
                    "",
                    "null",
                    "[]",
                    "{}",
                    "{\"flagged\":null}",
                    "{\"flagged\":0}",
                    "{\"flagged\":\"false\"}",
                    "{\"flagged\":true,\"flagged\":false}",
                    "{\"flagged\":false}{}")) {
                reply.set(malformed);
                assertThatThrownBy(
                                () -> inspector.inspect(INPUT, config, CREDENTIAL, texts, deadline(), ABORT, () -> {}))
                        .isInstanceOf(LlmExternalChatInspector.Unavailable.class)
                        .hasNoCause();
            }
            reply.set("{\"flagged\":false}");
            var boundary = List.of("x".repeat(16382), "b");
            assertThat(inspector.inspect(INPUT, config, CREDENTIAL, boundary, deadline(), ABORT, () -> {}))
                    .hasSize(2);
            assertThat(inputs.getLast().at("/messages/0/content").textValue()).hasSize(16384);
            var fence = new AtomicInteger();
            assertFailure(
                    () -> inspector.inspect(INPUT, config, CREDENTIAL, texts, deadline(), ABORT, () -> {
                        if (fence.incrementAndGet() == 2) throw new IOException(CREDENTIAL);
                    }),
                    503,
                    "service_unavailable");
            assertThat(fence).hasValue(2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void moderationNeverForwardsToAnArbitraryOriginOrReusesPresidioSettings() {
        try (var transport = new ApacheLlmTransport(1, Duration.ofSeconds(2))) {
            var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            for (String origin : List.of(
                    "https://example.com/v1/moderations",
                    "http://localhost/v1/moderations",
                    "http://user@127.0.0.1/v1/moderations",
                    "http://127.0.0.1/v1/moderations?query",
                    "http://127.0.0.1/v1/moderations#fragment",
                    "http://127.0.0.1/other")) {
                assertThatThrownBy(() -> new LlmExternalChatInspector(transport, targets, java.net.URI.create(origin)))
                        .isInstanceOf(IllegalArgumentException.class);
            }
        }
        var mod = moderationPolicy();
        record InvalidConfig(String endpoint, String language, List<String> entities) {}
        for (var cfg : List.of(
                new InvalidConfig("https://example.com/v1/moderations", null, List.of()),
                new InvalidConfig(mod.endpoint(), "en", List.of()),
                new InvalidConfig(mod.endpoint(), null, List.of("PERSON")))) {
            assertThatThrownBy(() -> new LlmExternalChatInspector.Config(
                            cfg.endpoint(),
                            INPUT,
                            ENFORCE,
                            BLOCK,
                            cfg.language(),
                            cfg.entities(),
                            500,
                            mod.inputMessages(),
                            mod.backend(),
                            false))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void moderationChecksAuthorityBeforeAndAfterEvenWithFailOpenAndOnlySendsSelectedInput() throws Exception {
        var requests = new CopyOnWriteArrayList<JsonNode>();
        var reply = new java.util.concurrent.atomic.AtomicReference<>("{\"results\":[{\"flagged\":false}]}");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/moderations", exchange -> {
            try (exchange) {
                requests.add(OpenAiChatJson.object(exchange.getRequestBody().readAllBytes()));
                respond(exchange, 200, reply.get());
            }
        });
        server.start();
        try (var transport = new ApacheLlmTransport(1, Duration.ofSeconds(2))) {
            var inspector = new LlmExternalChatInspector(
                    transport,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                    java.net.URI.create(
                            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/moderations"));
            var engine = new LlmChatGuardrails(inspector);
            var config = moderationPolicy();
            var prompt = prompt("private-history");
            prompt.withArray("messages").addObject().put("role", "assistant").put("content", "old-answer");
            prompt.withArray("messages").addObject().put("role", "system").put("content", "system-rule");
            prompt.withArray("messages").addObject().put("role", "user").put("content", "selected");
            assertThatThrownBy(
                            () -> inspector.inspect(INPUT, config, null, List.of("text"), deadline(), ABORT, () -> {}))
                    .isInstanceOf(LlmExternalChatInspector.Unavailable.class);
            assertFailure(
                    () -> inspector.inspect(INPUT, config, CREDENTIAL, List.of("raw-prompt"), deadline(), ABORT, () -> {
                        throw new icu.funkye.clever.auth.AuthenticationException(CREDENTIAL);
                    }),
                    401,
                    "invalid_api_key");
            assertFailure(
                    () -> inspector.inspect(INPUT, config, CREDENTIAL, List.of("raw-prompt"), deadline(), ABORT, () -> {
                        throw new IOException(CREDENTIAL);
                    }),
                    503,
                    "service_unavailable");
            assertThat(requests).isEmpty();
            var checks = new AtomicInteger();
            assertFailure(
                    () -> inspector.inspect(INPUT, config, CREDENTIAL, List.of("raw-prompt"), deadline(), ABORT, () -> {
                        if (checks.incrementAndGet() == 2)
                            throw new icu.funkye.clever.auth.AuthenticationException(CREDENTIAL);
                    }),
                    401,
                    "invalid_api_key");
            assertThat(requests).hasSize(1);
            assertThat(engine.inspectInput(null, config, CREDENTIAL, prompt, deadline(), ABORT))
                    .isFalse();
            assertThat(requests.getLast().path("input").stringValue()).isEqualTo("selected");
            var pair = List.of("first", "second");
            assertThatThrownBy(() -> inspector.inspect(INPUT, config, CREDENTIAL, pair, deadline(), ABORT, () -> {}))
                    .isInstanceOf(LlmExternalChatInspector.Unavailable.class);
            reply.set("{\"results\":[{\"flagged\":false},{\"flagged\":true}]}");
            var decisions = inspector.inspect(INPUT, config, CREDENTIAL, pair, deadline(), ABORT, () -> {});
            assertThat(requests.getLast().path("input")).isEqualTo(OpenAiChatJson.JSON.valueToTree(pair));
            assertThat(decisions.getFirst().isEmpty()).isTrue();
            assertThat(decisions.getLast().cardinality())
                    .isEqualTo(pair.getLast().length());
            for (String invalid : List.of(
                    "",
                    "null",
                    "[]",
                    "{}",
                    "{\"results\":false}",
                    "{\"results\":[]}",
                    "{\"results\":[null]}",
                    "{\"results\":[{}]}",
                    "{\"results\":[{\"flagged\":0}]}",
                    "{\"results\":[{\"flagged\":false,\"flagged\":true}]}")) {
                reply.set(invalid);
                assertThatThrownBy(() -> inspector.inspect(
                                INPUT, config, CREDENTIAL, List.of("text"), deadline(), ABORT, () -> {}))
                        .isInstanceOf(LlmExternalChatInspector.Unavailable.class);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void moderationValidatesBackendWindowAndFixedDestination() {
        var value = OpenAiChatJson.JSON
                .createObjectNode()
                .put("backend", "openai_moderation")
                .put("direction", "input")
                .put("mode", "enforce")
                .put("action", "block")
                .put("timeout_ms", 1000);
        var config = LlmExternalChatInspector.Config.parse(value);
        assertThat(config.endpoint()).isEqualTo("https://api.openai.com/v1/moderations");
        assertThat(config.toJson().has("endpoint")).isFalse();
        assertThat(LlmExternalChatInspector.Config.parse(config.toJson())).isEqualTo(config);
        for (String field : List.of("endpoint", "language", "entities", "credential", "fail_open", "unknown")) {
            assertThatThrownBy(() -> LlmExternalChatInspector.Config.parse(
                            value.deepCopy().put(field, "invalid")))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (String field : List.of("backend", "mode", "direction", "action", "timeout_ms", "input_messages")) {
            assertThatThrownBy(() -> LlmExternalChatInspector.Config.parse(
                            value.deepCopy().putNull(field)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (var invalid : List.of(
                value.deepCopy().put("direction", "both"),
                value.deepCopy().put("action", "redact"),
                value.deepCopy().put("timeout_ms", 49),
                value.deepCopy().put("timeout_ms", 2001),
                value.deepCopy().put("backend", "unknown"))) {
            assertThatThrownBy(() -> LlmExternalChatInspector.Config.parse(invalid))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        value.put("input_messages", "latest_turn").put("fail_open", true);
        var latest = LlmExternalChatInspector.Config.parse(value);
        assertThat(latest.toJson()).isEqualTo(value);
    }

    @Test
    void validAnalyzerAllowsBlocksAndRedactsAfterLocalRules() throws Exception {
        try (var fixture = new Fixture((exchange, request) ->
                respond(exchange, 200, request.path("text").stringValue().contains("secret") ? DETECTED : "[]"))) {
            var redact = fixture.config(BOTH, ENFORCE, REDACT);
            assertThat(LlmExternalChatInspector.Config.parse(redact.toJson())).isEqualTo(redact);
            var local = new LlmChatGuardrails.Policy(
                    ENFORCE, List.of(new LlmChatGuardrails.Rule(INPUT, REDACT, "private-local")));
            var body = prompt("private-local");
            assertThat(fixture.engine.inspectInput(local, redact, CREDENTIAL, body, deadline(), ABORT))
                    .isTrue();
            assertThat(message(body)).isEqualTo("[REDACTED]");
            var sent = fixture.requests.getFirst();
            assertThat(sent.authorization()).isEqualTo("Bearer " + CREDENTIAL);
            assertThat(sent.method()).isEqualTo("POST");
            assertThat(sent.body().propertyNames()).containsExactlyInAnyOrder("text", "language", "entities");
            assertThat(sent.body().path("text").stringValue()).isEqualTo("[REDACTED]");
            assertThat(sent.body().path("language").stringValue()).isEqualTo("en");
            assertThat(sent.body().path("entities").path(0).stringValue()).isEqualTo("EMAIL_ADDRESS");

            var allow = prompt("plain text");
            assertThat(fixture.engine.inspectInput(null, redact, null, allow, deadline(), ABORT))
                    .isFalse();
            assertThat(message(allow)).isEqualTo("plain text");
            assertThat(fixture.requests.getLast().authorization()).isNull();

            var blocked = prompt("😀 secret");
            assertFailure(
                    () -> fixture.engine.inspectInput(
                            null, fixture.config(INPUT, ENFORCE, BLOCK), CREDENTIAL, blocked, deadline(), ABORT),
                    422,
                    "guardrail_blocked");
            assertThat(message(blocked)).isEqualTo("😀 secret");

            var redactInput = prompt("😀 secret detail");
            assertThat(fixture.engine.inspectInput(null, redact, null, redactInput, deadline(), ABORT))
                    .isTrue();
            assertThat(message(redactInput)).isEqualTo("😀 [REDACTED] detail");
            var protectedOutput = fixture.engine.inspectOutput(
                    null, redact, null, completion("😀 secret detail"), false, deadline(), ABORT);
            assertThat(protectedOutput.reusable()).isFalse();
            assertThat(OpenAiChatJson.object(protectedOutput.response().body())
                            .at("/choices/0/message/content")
                            .stringValue())
                    .isEqualTo("😀 [REDACTED] detail");
            assertFailure(
                    () -> fixture.engine.inspectOutput(
                            null, redact, null, completion("😀 secret detail"), true, deadline(), ABORT),
                    422,
                    "guardrail_blocked");
        }
    }

    @Test
    void narrowedLocalWindowDoesNotNarrowExternalInspection() throws Exception {
        try (var fixture = new Fixture((exchange, request) ->
                respond(exchange, 200, request.path("text").stringValue().contains("secret") ? DETECTED : "[]"))) {
            var local = LlmChatGuardrails.Policy.parse(
                    OpenAiChatJson.JSON.readTree(
                            """
                    {"mode":"enforce","input_messages":"latest_turn","rules":[
                      {"direction":"input","action":"block","literal":"secret"}]}
                    """));
            var body = OpenAiChatJson.request(
                    """
                    {"model":"chat","messages":[{"role":"user","content":"xxsecret"},
                      {"role":"assistant","content":"answered"},{"role":"user","content":"clean"}]}
                    """
                            .getBytes(StandardCharsets.UTF_8));
            assertFailure(
                    () -> fixture.engine.inspectInput(
                            local, fixture.config(INPUT, ENFORCE, BLOCK), CREDENTIAL, body, deadline(), ABORT),
                    422,
                    "guardrail_blocked");
            assertThat(fixture.requests.getFirst().body().path("text").asText()).isEqualTo("xxsecret");
        }
    }

    @Test
    void externalInputWindowIsOptionalAndStrict() {
        var config = new LlmExternalChatInspector.Config(
                "https://example.test/analyze", INPUT, ENFORCE, BLOCK, "en", List.of("EMAIL_ADDRESS"), 500);
        assertThat(config.toJson().has("input_messages")).isFalse();
        assertThat(LlmExternalChatInspector.Config.parse(config.toJson().put("input_messages", "all")))
                .isEqualTo(config);
        assertThatThrownBy(() -> LlmExternalChatInspector.Config.parse(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LlmExternalChatInspector.Config.parse(OpenAiChatJson.JSON.createArrayNode()))
                .isInstanceOf(IllegalArgumentException.class);
        var missing = config.toJson().put("input_messages", "all");
        missing.remove("language");
        for (var bad : List.of(
                config.toJson().putNull("input_messages"),
                config.toJson().put("input_messages", "Latest_Turn"),
                config.toJson().put("input_messages", 1),
                config.toJson().put("input_message", "latest_turn"),
                missing)) {
            assertThatThrownBy(() -> LlmExternalChatInspector.Config.parse(bad))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void malformedHistoryFailsBeforePresidioDispatchInBothWindows() throws Exception {
        try (var fixture = new Fixture((exchange, request) -> respond(exchange, 200, "[]"))) {
            var body = prompt("current");
            body.putArray("messages").addNull().addObject().put("role", "user").put("content", "current");
            for (var window : List.of("all", "latest_turn")) {
                var config = LlmExternalChatInspector.Config.parse(
                        fixture.config(INPUT, ENFORCE, BLOCK).toJson().put("input_messages", window));
                assertFailure(
                        () -> fixture.engine.inspectInput(null, config, null, body, deadline(), ABORT),
                        503,
                        "guardrail_unavailable");
            }
            assertThat(fixture.requests).isEmpty();
        }
    }

    @Test
    void externalInputInspectionBlocksRatherThanRedactingToolArguments() throws Exception {
        try (var fixture = new Fixture((exchange, request) ->
                respond(exchange, 200, request.path("text").stringValue().contains("secret") ? DETECTED : "[]"))) {
            var body = prompt("clean");
            var messages = body.withArray("messages");
            messages.addObject()
                    .put("role", "assistant")
                    .putNull("content")
                    .putArray("tool_calls")
                    .addObject()
                    .put("id", "call-private-id")
                    .put("type", "function")
                    .putObject("function")
                    .put("name", "lookup")
                    .put("arguments", "AAsecretZZ");
            messages.addObject()
                    .put("role", "tool")
                    .put("tool_call_id", "call-private-id")
                    .put("content", "ok");
            var before = body.deepCopy();
            assertFailure(
                    () -> fixture.engine.inspectInput(
                            null, fixture.config(INPUT, ENFORCE, REDACT), null, body, deadline(), ABORT),
                    422,
                    "guardrail_blocked");
            assertThat(body).isEqualTo(before);
            assertThat(fixture.requests)
                    .extracting(call -> call.body().path("text").asText())
                    .contains("lookup", "AAsecretZZ")
                    .doesNotContain("call-private-id");

            fixture.requests.clear();
            var latest = LlmExternalChatInspector.Config.parse(
                    fixture.config(INPUT, ENFORCE, REDACT).toJson().put("input_messages", "latest_turn"));
            assertThat(fixture.engine.inspectInput(null, latest, null, body, deadline(), ABORT))
                    .isFalse();
            assertThat(fixture.requests)
                    .extracting(call -> call.body().path("text").asText())
                    .containsExactly("ok");
            messages.remove(2);
            assertFailure(
                    () -> fixture.engine.inspectInput(null, latest, null, body, deadline(), ABORT),
                    422,
                    "guardrail_blocked");
        }
    }

    @Test
    void latestTurnSendsOnlySelectedTextAndRedactsOnlyItsOriginalSlots() throws Exception {
        try (var fixture = new Fixture((exchange, request) ->
                respond(exchange, 200, request.path("text").stringValue().contains("secret") ? DETECTED : "[]"))) {
            var config = LlmExternalChatInspector.Config.parse(
                    fixture.config(BOTH, ENFORCE, REDACT).toJson().put("input_messages", "latest_turn"));
            assertThat(LlmExternalChatInspector.Config.parse(config.toJson())).isEqualTo(config);
            var body = (ObjectNode)
                    OpenAiChatJson.JSON.readTree(
                            """
                    {"messages":[{"role":"system","content":"secret policy"},
                      {"role":"user","content":"old secret"},{"role":"assistant","content":"answered"},
                      {"role":"user","content":[{"type":"text","text":"😀 secret"}]},
                      {"role":"tool","content":"tool result"},
                      {"role":"assistant","content":"prefill","reasoning_content":"reasoning"},
                      {"role":"developer","content":"secret instruction"}]}
                    """);
            assertThat(fixture.engine.inspectInput(null, config, null, body, deadline(), ABORT))
                    .isTrue();
            assertThat(fixture.requests)
                    .extracting(call -> call.body().path("text").asText())
                    .containsExactly("😀 secret", "tool result", "prefill", "reasoning");
            assertThat(body.at("/messages/1/content").asText()).isEqualTo("old secret");
            assertThat(body.at("/messages/3/content/0/text").asText()).isEqualTo("😀 [REDACTED]");

            var output = fixture.engine.inspectOutput(
                    null, config, null, completion("😀 secret answer"), false, deadline(), ABORT);
            assertThat(OpenAiChatJson.object(output.response().body())
                            .at("/choices/0/message/content")
                            .asText())
                    .isEqualTo("😀 [REDACTED] answer");
            assertThat(fixture.requests.getLast().body().path("text").asText()).isEqualTo("😀 secret answer");
        }
    }

    @Test
    void latestTurnDoesNotNarrowLocalEnforcementOrSendInstructionOnlyInput() throws Exception {
        try (var fixture = new Fixture((exchange, request) -> respond(exchange, 200, "[]"))) {
            var config = LlmExternalChatInspector.Config.parse(
                    fixture.config(INPUT, ENFORCE, BLOCK).toJson().put("input_messages", "latest_turn"));
            var body = prompt("private");
            ((ObjectNode) body.at("/messages/0")).put("role", "system");
            assertThat(fixture.engine.inspectInput(null, config, null, body, deadline(), ABORT))
                    .isFalse();
            var local =
                    new LlmChatGuardrails.Policy(ENFORCE, List.of(new LlmChatGuardrails.Rule(INPUT, BLOCK, "private")));
            assertFailure(
                    () -> fixture.engine.inspectInput(local, config, null, body, deadline(), ABORT),
                    422,
                    "guardrail_blocked");
            assertThat(fixture.requests).isEmpty();
        }
    }

    @Test
    void onlyProjectedTextPartsReachTheAnalyzer() throws Exception {
        try (var fixture = new Fixture((exchange, request) -> respond(exchange, 200, "[]"))) {
            var input = OpenAiChatJson.request(
                    """
                    {"model":"private-alias","messages":[{"role":"user","content":[
                        {"type":"text","text":"split "},
                        {"type":"image_url","image_url":{"url":"https://private-media.test/image"}},
                        {"type":"text","text":"together"}
                    ]}]}
                    """
                            .getBytes(StandardCharsets.UTF_8));
            assertThat(fixture.engine.inspectInput(
                            null, fixture.config(INPUT, ENFORCE, BLOCK), null, input, deadline(), ABORT))
                    .isFalse();
            assertThat(fixture.requests).singleElement().satisfies(request -> assertThat(
                            request.body().path("text").stringValue())
                    .isEqualTo("split together"));
        }
    }

    @Test
    void analyzerHttpFailureIsSanitizedAndMonitorRemainsFailOpen() throws Exception {
        try (var fixture = new Fixture(
                (exchange, request) -> respond(exchange, 502, "{\"sensitive\":\"raw-prompt " + CREDENTIAL + "\"}"))) {
            var enforce = fixture.config(BOTH, ENFORCE, BLOCK);
            var monitor = fixture.config(BOTH, MONITOR, BLOCK);
            assertFailure(
                    () -> fixture.engine.inspectInput(
                            null, enforce, CREDENTIAL, prompt("raw-prompt"), deadline(), ABORT),
                    503,
                    "guardrail_unavailable");
            assertFailure(
                    () -> fixture.engine.inspectOutput(
                            null, enforce, CREDENTIAL, completion("raw-prompt"), false, deadline(), ABORT),
                    502,
                    "guardrail_unavailable");

            var input = prompt("raw-prompt");
            assertThat(fixture.engine.inspectInput(null, monitor, CREDENTIAL, input, deadline(), ABORT))
                    .isTrue();
            assertThat(message(input)).isEqualTo("raw-prompt");
            var output = completion("raw-prompt");
            var inspected = fixture.engine.inspectOutput(null, monitor, CREDENTIAL, output, false, deadline(), ABORT);
            assertThat(inspected.response()).isSameAs(output);
            assertThat(inspected.reusable()).isFalse();
            assertThat(fixture.events)
                    .containsExactly(
                            new LlmChatGuardrails.Event(INPUT, ENFORCE, ERROR),
                            new LlmChatGuardrails.Event(OUTPUT, ENFORCE, ERROR),
                            new LlmChatGuardrails.Event(INPUT, MONITOR, ERROR),
                            new LlmChatGuardrails.Event(OUTPUT, MONITOR, ERROR));
        }
    }

    @Test
    void malformedResultsFailClosedIncludingUtf8OffsetsAndDuplicateMembers() throws Exception {
        var invalid = List.of(
                "[{\"entity_type\":\"EMAIL_ADDRESS\",\"score\":1,\"start\":1,\"start\":2,\"end\":3}]",
                "[{\"entity_type\":\"EMAIL_ADDRESS\",\"score\":-1e-10000,\"start\":0,\"end\":1}]",
                "[{\"entity_type\":\"EMAIL_ADDRESS\",\"score\":1,\"start\":0,\"end\":3}]",
                "[{\"entity_type\":\"USER_NAME\",\"score\":1,\"start\":0,\"end\":1}]",
                "[] []",
                " ".repeat(65_536) + "[]");
        for (var body : invalid) {
            try (var fixture = new Fixture((exchange, request) -> respond(exchange, 200, body))) {
                assertFailure(
                        () -> fixture.engine.inspectInput(
                                null, fixture.config(INPUT, ENFORCE, REDACT), null, prompt("😀x"), deadline(), ABORT),
                        503,
                        "guardrail_unavailable");
            }
        }
        try (var fixture = new Fixture(
                (exchange, request) -> send(exchange, 200, new byte[] {'[', '"', (byte) 0xc3, '(', '"', ']'}))) {
            assertFailure(
                    () -> fixture.engine.inspectInput(
                            null, fixture.config(INPUT, ENFORCE, REDACT), null, prompt("😀x"), deadline(), ABORT),
                    503,
                    "guardrail_unavailable");
        }
    }

    @Test
    void timeoutAfterHeadersUsesTheFullBodyDeadline() throws Exception {
        var release = new CountDownLatch(1);
        try (var fixture = new Fixture((exchange, request) -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write('[');
            exchange.getResponseBody().flush();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        })) {
            var config = new LlmExternalChatInspector.Config(
                    fixture.url(), INPUT, ENFORCE, BLOCK, "en", List.of("EMAIL_ADDRESS"), 500);
            long started = System.nanoTime();
            try {
                assertFailure(
                        () -> fixture.engine.inspectInput(
                                null, config, CREDENTIAL, prompt("raw-prompt"), deadline(), ABORT),
                        503,
                        "guardrail_unavailable");
                assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
                assertThat(fixture.requests).hasSize(1);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void stalledAuthorizationRespectsThePhaseDeadlineInBothModes() throws Exception {
        try (var fixture = new Fixture((exchange, request) -> respond(exchange, 200, "[]"))) {
            for (var mode : List.of(ENFORCE, MONITOR)) {
                var blocked = new BlockingAuthorization(1);
                var config = new LlmExternalChatInspector.Config(
                        fixture.url(), INPUT, mode, BLOCK, "en", List.of("EMAIL_ADDRESS"), 500);
                var input = prompt("raw-prompt");
                var call = new FutureTask<>(() -> {
                    if (mode == ENFORCE) {
                        assertFailure(
                                () -> fixture.engine.inspectInput(
                                        null, config, CREDENTIAL, input, deadline(), ABORT, blocked),
                                503,
                                "guardrail_unavailable");
                        return true;
                    }
                    return fixture.engine.inspectInput(null, config, CREDENTIAL, input, deadline(), ABORT, blocked);
                });
                Thread.startVirtualThread(call);
                try {
                    assertThat(blocked.entered.await(2, TimeUnit.SECONDS)).isTrue();
                    assertThat(call.get(2, TimeUnit.SECONDS)).isTrue();
                    assertThat(message(input)).isEqualTo("raw-prompt");
                    assertThat(fixture.requests).isEmpty();
                } finally {
                    blocked.finish();
                }
                assertThat(fixture.requests).isEmpty();
            }
        }
    }

    @Test
    void aClientAbortReturnsWhileAuthorizationIsStillBlocked() throws Exception {
        try (var fixture = new Fixture((exchange, request) -> respond(exchange, 200, "[]"))) {
            var blocked = new BlockingAuthorization(1);
            var disconnected = new CompletableFuture<Void>();
            var abort = new RequestAbortSignal() {
                @Override
                public boolean isAborted() {
                    return disconnected.isDone();
                }

                @Override
                public CompletionStage<Void> whenAborted() {
                    return disconnected.minimalCompletionStage();
                }
            };
            var config = fixture.config(INPUT, MONITOR, BLOCK);
            var call = new FutureTask<>(() -> fixture.engine.inspectInput(
                    null, config, CREDENTIAL, prompt("raw-prompt"), deadline(), abort, blocked));
            Thread.startVirtualThread(call);
            try {
                assertThat(blocked.entered.await(2, TimeUnit.SECONDS)).isTrue();
                disconnected.complete(null);
                assertThat(call.get(1, TimeUnit.SECONDS)).isTrue();
            } finally {
                blocked.finish();
            }
            assertThat(fixture.requests).isEmpty();
        }
    }

    @Test
    void timedOutWorkersKeepTheirPermitsUntilTheyActuallyExit() throws Exception {
        try (var fixture = new Fixture((exchange, request) -> respond(exchange, 200, "[]"))) {
            int slots = LlmExternalChatInspector.MAX_IN_FLIGHT;
            var blocked = new BlockingAuthorization(slots);
            var config = fixture.config(INPUT, MONITOR, BLOCK);
            var calls = new ArrayList<FutureTask<Boolean>>();
            try {
                for (int i = 0; i < slots; i++) {
                    var call = new FutureTask<>(() -> fixture.engine.inspectInput(
                            null, config, CREDENTIAL, prompt("raw-prompt"), deadline(), ABORT, blocked));
                    calls.add(call);
                    Thread.startVirtualThread(call);
                }
                assertThat(blocked.entered.await(2, TimeUnit.SECONDS)).isTrue();
                for (var call : calls) assertThat(call.get(3, TimeUnit.SECONDS)).isTrue();
                assertThat(fixture.requests).isEmpty();

                var extra = new AtomicInteger();
                assertThat(fixture.engine.inspectInput(
                                null,
                                config,
                                CREDENTIAL,
                                prompt("raw-prompt"),
                                deadline(),
                                ABORT,
                                extra::incrementAndGet))
                        .isTrue();
                assertFailure(
                        () -> fixture.engine.inspectInput(
                                null,
                                fixture.config(INPUT, ENFORCE, BLOCK),
                                CREDENTIAL,
                                prompt("raw-prompt"),
                                deadline(),
                                ABORT,
                                extra::incrementAndGet),
                        503,
                        "guardrail_unavailable");
                assertThat(extra).hasValue(0);
            } finally {
                blocked.finish();
            }

            assertThat(fixture.requests).isEmpty();
            assertThat(fixture.engine.inspectInput(null, config, CREDENTIAL, prompt("allowed"), deadline(), ABORT))
                    .isFalse();
            assertThat(fixture.requests).hasSize(1);
        }
    }

    @Test
    void rejectsExcessTextInvalidCredentialsAndChangedAuthorizationBeforeDispatch() throws Exception {
        try (var fixture = new Fixture((exchange, request) -> respond(exchange, 200, "[]"))) {
            var config = fixture.config(INPUT, ENFORCE, BLOCK);
            assertFailure(
                    () -> fixture.engine.inspectInput(
                            null, config, null, prompt("x".repeat(16_385)), deadline(), ABORT),
                    503,
                    "guardrail_unavailable");
            assertFailure(
                    () -> fixture.engine.inspectInput(
                            null, config, null, prompt(String.valueOf((char) 0xd800)), deadline(), ABORT),
                    503,
                    "guardrail_unavailable");
            assertFailure(
                    () -> fixture.engine.inspectInput(
                            null, config, "unsafe\r\n" + CREDENTIAL, prompt("raw-prompt"), deadline(), ABORT),
                    503,
                    "guardrail_unavailable");
            assertFailure(
                    () -> fixture.engine.inspectInput(
                            null, config, CREDENTIAL, prompt("raw-prompt"), deadline(), ABORT, () -> {
                                throw new IOException("raw-prompt " + CREDENTIAL);
                            }),
                    503,
                    "guardrail_unavailable");

            var unapproved = new LlmChatGuardrails(
                    new LlmExternalChatInspector(fixture.transport, new UpstreamTargetPolicy(Set.of(), false)));
            assertFailure(
                    () -> unapproved.inspectInput(null, config, CREDENTIAL, prompt("raw-prompt"), deadline(), ABORT),
                    503,
                    "guardrail_unavailable");
            assertThat(fixture.requests).isEmpty();
        }
    }

    @Test
    void rejectsRedirectsWithoutForwardingPromptOrCredentialToAnotherPath() throws Exception {
        try (var fixture = new Fixture((exchange, request) -> {
            exchange.getResponseHeaders().set("Location", "/elsewhere");
            respond(exchange, 307, "[]");
        })) {
            var redirected = new AtomicInteger();
            fixture.server.createContext("/elsewhere", exchange -> {
                redirected.incrementAndGet();
                try (exchange) {
                    respond(exchange, 200, "[]");
                }
            });
            assertFailure(
                    () -> fixture.engine.inspectInput(
                            null,
                            fixture.config(INPUT, ENFORCE, BLOCK),
                            CREDENTIAL,
                            prompt("raw-prompt"),
                            deadline(),
                            ABORT),
                    503,
                    "guardrail_unavailable");
            assertThat(fixture.requests).hasSize(1);
            assertThat(redirected).hasValue(0);
        }
    }

    @Test
    void rejectsUnsafeConfigAndKeepsBearerMaterialOutOfErrors() {
        for (var endpoint : List.of(
                "file:///analyze",
                "https://example.test/other",
                "https://example.test/analyze?",
                "https://private-secret@example.test/analyze",
                "https://example.test/analyze#fragment",
                "https://example.test/config/../analyze",
                "https://example.test:0/analyze")) {
            assertThatThrownBy(() -> new LlmExternalChatInspector.Config(
                            endpoint, INPUT, ENFORCE, BLOCK, "en", List.of("EMAIL_ADDRESS"), 500))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Invalid external Chat inspector configuration.");
        }
        assertThatThrownBy(() -> LlmExternalChatInspector.validateCredential(CREDENTIAL + "\n"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining(CREDENTIAL);
    }

    @Test
    void externalSseEnforcementMasksFragmentedTextBeforeAnyDownstreamEvent() throws Exception {
        try (var fixture = new Fixture((exchange, request) -> respond(exchange, 200, DETECTED))) {
            var downstream = new Sink();
            var provider = stream(sink -> {
                sink.write(chunk("😀 sec", false));
                assertThat(downstream.frames).isEmpty();
                sink.write(chunk("ret tail", true));
                sink.write(OpenAiStreamChunks.DONE);
                assertThat(downstream.frames).isEmpty();
            });
            var result = fixture.engine.inspectOutput(
                    null, fixture.config(OUTPUT, ENFORCE, REDACT), CREDENTIAL, provider, false, deadline(), ABORT);
            result.response().stream().produce(downstream);
            assertThat(result.reusable()).isFalse();
            assertThat(downstream.frames).hasSize(3);
            assertThat(delta(downstream.frames.getFirst())).isEqualTo("😀 [REDACTED]");
            assertThat(delta(downstream.frames.get(1))).isEqualTo(" tail");
            assertThat(downstream.frames.getLast()).isEqualTo("data: [DONE]\n\n");
            assertThat(fixture.requests).singleElement().satisfies(request -> assertThat(
                            request.body().path("text").stringValue())
                    .isEqualTo("😀 secret tail"));
        }
    }

    @Test
    void externalSseWithholdsOutputWhenAuthorizationChangesDuringInspection() throws Exception {
        try (var fixture = new Fixture((exchange, request) -> respond(exchange, 200, "[]"))) {
            var downstream = new Sink();
            var provider = stream(sink -> {
                sink.write(chunk("raw-prompt", true));
                sink.write(OpenAiStreamChunks.DONE);
            });
            var checks = new AtomicInteger();
            var protectedOutput = fixture.engine.inspectOutput(
                    null,
                    fixture.config(OUTPUT, ENFORCE, BLOCK),
                    CREDENTIAL,
                    provider,
                    false,
                    deadline(),
                    ABORT,
                    () -> {
                        if (checks.incrementAndGet() > 1) throw new IOException("raw-prompt " + CREDENTIAL);
                    });
            protectedOutput.response().stream().produce(downstream);
            assertThat(fixture.requests).hasSize(1);
            assertThat(checks).hasValue(2);
            assertThat(downstream.frames)
                    .singleElement()
                    .asString()
                    .contains("guardrail_unavailable")
                    .doesNotContain("raw-prompt", CREDENTIAL, "[DONE]");
        }
    }

    @Test
    void externalSseMonitorKeepsContentProgressiveAndRecordsTerminalVerdict() throws Exception {
        try (var fixture = new Fixture((exchange, request) -> respond(exchange, 200, DETECTED))) {
            var downstream = new Sink();
            var provider = stream(sink -> {
                sink.write(chunk("😀 sec", false));
                assertThat(downstream.frames).hasSize(1);
                assertThat(fixture.requests).isEmpty();
                sink.write(chunk("ret tail", true));
                assertThat(downstream.frames).hasSize(2);
                assertThat(fixture.requests).isEmpty();
                sink.write(OpenAiStreamChunks.DONE);
            });
            var result = fixture.engine.inspectOutput(
                    null, fixture.config(OUTPUT, MONITOR, BLOCK), null, provider, false, deadline(), ABORT);
            result.response().stream().produce(downstream);
            assertThat(downstream.frames).hasSize(3);
            assertThat(delta(downstream.frames.getFirst())).isEqualTo("😀 sec");
            assertThat(delta(downstream.frames.get(1))).isEqualTo("ret tail");
            assertThat(downstream.frames.getLast()).isEqualTo("data: [DONE]\n\n");
            assertThat(fixture.events)
                    .containsExactly(new LlmChatGuardrails.Event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.BLOCK));
        }
    }

    @Test
    void monitoringStopsWithTheDownstreamBeforeTerminalInspection() throws Exception {
        try (var fixture = new Fixture((exchange, request) -> respond(exchange, 200, "[]"))) {
            var downstream = new Sink();
            var provider = stream(sink -> {
                assertThat(sink.isOpen()).isTrue();
                sink.write(chunk("first", false));
                downstream.open = false;
                if (sink.isOpen()) sink.write(OpenAiStreamChunks.DONE);
            });
            var result = fixture.engine.inspectOutput(
                    null, fixture.config(OUTPUT, MONITOR, BLOCK), CREDENTIAL, provider, false, deadline(), ABORT);
            result.response().stream().produce(downstream);
            assertThat(downstream.frames).hasSize(1);
            assertThat(delta(downstream.frames.getFirst())).isEqualTo("first");
            assertThat(fixture.requests).isEmpty();
        }
    }

    @Test
    void externalSseWithholdsOrClosesOutputWhenThePolicyChangesDuringInspection() throws Exception {
        var denials = List.of(
                new LlmCallerAccess.Denied(),
                new LlmCallerAccess.IpRestricted(),
                new LlmRegistry.Conflict(),
                new OpenAiApi.Failure(
                        409,
                        "invalid_request_error",
                        "chat_policy_changed",
                        "model",
                        "The model's Chat policy changed."));
        // A valid verdict and a malformed analyzer document must both yield to the policy change.
        for (var reply : List.of("[]", "{}")) {
            for (var denial : denials) {
                for (var mode : List.of(MONITOR, ENFORCE)) {
                    try (var fixture = new Fixture((exchange, request) -> respond(exchange, 200, reply))) {
                        var downstream = new Sink();
                        var provider = stream(sink -> {
                            sink.write(chunk("raw-prompt", true));
                            sink.write(OpenAiStreamChunks.DONE);
                            if (mode == MONITOR) {
                                assertThat(sink.isOpen()).isFalse();
                                sink.write(chunk("after error", true));
                            }
                        });
                        var checks = new AtomicInteger();
                        var result = fixture.engine.inspectOutput(
                                null,
                                fixture.config(OUTPUT, mode, BLOCK),
                                CREDENTIAL,
                                provider,
                                false,
                                deadline(),
                                ABORT,
                                () -> {
                                    if (checks.incrementAndGet() == 2) throw denial;
                                });
                        result.response().stream().produce(downstream);
                        assertThat(fixture.requests)
                                .as("reply %s mode %s denial %s", reply, mode, denial)
                                .hasSize(1);
                        assertThat(checks)
                                .as("reply %s mode %s denial %s", reply, mode, denial)
                                .hasValue(2);
                        String code =
                                switch (denial) {
                                    case OpenAiApi.Failure failure -> failure.code;
                                    case LlmCallerAccess.IpRestricted restricted -> "ip_restricted";
                                    default -> "model_access_denied";
                                };
                        assertThat(downstream.frames).hasSize(mode == MONITOR ? 2 : 1);
                        if (mode == MONITOR)
                            assertThat(delta(downstream.frames.getFirst())).isEqualTo("raw-prompt");
                        assertThat(downstream.frames.getLast())
                                .contains(code)
                                .doesNotContain("raw-prompt", CREDENTIAL, "[DONE]");
                    }
                }
            }
        }
    }

    @Test
    void explicitPolicyChangeFailurePropagatesUnchangedInBothModes() throws Exception {
        try (var fixture = new Fixture((exchange, request) -> respond(exchange, 200, "[]"))) {
            for (var mode : List.of(MONITOR, ENFORCE)) {
                for (int failing : List.of(1, 2)) {
                    fixture.requests.clear();
                    var config = fixture.config(INPUT, mode, BLOCK);
                    var checks = new AtomicInteger();
                    String safe = "The model's Chat policy changed. Submit a new request.";
                    var failure =
                            new OpenAiApi.Failure(409, "invalid_request_error", "chat_policy_changed", "model", safe);
                    assertThatThrownBy(() -> fixture.engine.inspectInput(
                                    null, config, CREDENTIAL, prompt("raw-prompt"), deadline(), ABORT, () -> {
                                        if (checks.incrementAndGet() == failing) throw failure;
                                    }))
                            .isSameAs(failure);
                    assertThat(failure.status).isEqualTo(409);
                    assertThat(failure.code).isEqualTo("chat_policy_changed");
                    // Callback 1 runs before the analyzer request, callback 2 after a clean verdict.
                    assertThat(fixture.requests).hasSize(failing == 1 ? 0 : 1);
                }
            }
            // Monitor mode may tolerate a transport failure, but never an explicit denial.
            fixture.requests.clear();
            var monitor = fixture.config(INPUT, MONITOR, BLOCK);
            assertThat(fixture.engine.inspectInput(
                            null, monitor, CREDENTIAL, prompt("raw-prompt"), deadline(), ABORT, () -> {
                                throw new IOException("raw-prompt " + CREDENTIAL);
                            }))
                    .isTrue();
            assertFailure(
                    () -> fixture.engine.inspectInput(
                            null, monitor, CREDENTIAL, prompt("raw-prompt"), deadline(), ABORT, () -> {
                                throw new icu.funkye.clever.auth.AuthenticationException(CREDENTIAL);
                            }),
                    401,
                    "invalid_api_key");
            assertThat(fixture.requests).isEmpty();
        }
    }

    private static void assertFailure(
            org.assertj.core.api.ThrowableAssert.ThrowingCallable action, int status, String code) {
        assertThatThrownBy(action).isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> {
            assertThat(failure.status).isEqualTo(status);
            assertThat(failure.code).isEqualTo(code);
            assertThat(failure)
                    .hasNoCause()
                    .hasMessageNotContaining("raw-prompt")
                    .hasMessageNotContaining(CREDENTIAL);
        });
    }

    private static long deadline() {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    }

    private static ObjectNode prompt(String content) {
        var node = OpenAiChatJson.JSON.createObjectNode().put("model", "chat");
        node.putArray("messages").addObject().put("role", "user").put("content", content);
        return node;
    }

    private static String message(ObjectNode request) {
        return request.at("/messages/0/content").stringValue();
    }

    private static GatewayResponse completion(String content) {
        var node = OpenAiChatJson.JSON.createObjectNode().put("object", "chat.completion");
        node.putArray("choices").addObject().putObject("message").put("content", content);
        return OpenAiApi.json(200, node);
    }

    private static GatewayResponse stream(GatewayBodyStream producer) {
        return GatewayResponse.stream(200, Map.of("content-type", "text/event-stream"), producer);
    }

    private static byte[] chunk(String content, boolean terminal) {
        var node = OpenAiChatJson.JSON.createObjectNode().put("object", "chat.completion.chunk");
        var choice = node.putArray("choices").addObject().put("index", 0);
        if (terminal) choice.put("finish_reason", "stop");
        else choice.putNull("finish_reason");
        choice.putObject("delta").put("content", content);
        return OpenAiStreamChunks.frame(OpenAiChatJson.JSON.writeValueAsBytes(node));
    }

    private static String delta(String frame) {
        return OpenAiChatJson.object(frame.substring("data: ".length()).strip().getBytes(StandardCharsets.UTF_8))
                .at("/choices/0/delta/content")
                .stringValue();
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        send(exchange, status, body.getBytes(StandardCharsets.UTF_8));
    }

    private static void send(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    @FunctionalInterface
    private interface AnalyzerResponse {
        void respond(HttpExchange exchange, JsonNode request) throws IOException;
    }

    private record Request(String method, String authorization, JsonNode body) {}

    private static final class BlockingAuthorization implements LlmExternalChatInspector.BeforeDispatch {
        private final CountDownLatch entered;
        private final CountDownLatch release = new CountDownLatch(1);
        private final List<Thread> workers = new CopyOnWriteArrayList<>();

        private BlockingAuthorization(int expected) {
            entered = new CountDownLatch(expected);
        }

        @Override
        public void run() {
            workers.add(Thread.currentThread());
            entered.countDown();
            while (true) {
                try {
                    release.await();
                    return;
                } catch (InterruptedException e) {
                    // A synchronous resolver or callback can swallow interruption and return later.
                }
            }
        }

        private void finish() throws InterruptedException {
            release.countDown();
            for (var worker : workers)
                assertThat(worker.join(Duration.ofSeconds(2))).isTrue();
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final HttpServer server;
        private final ApacheLlmTransport transport = new ApacheLlmTransport(2, Duration.ofSeconds(2));
        private final List<Request> requests = new CopyOnWriteArrayList<>();
        private final List<LlmChatGuardrails.Event> events = new CopyOnWriteArrayList<>();
        private final LlmChatGuardrails engine = new LlmChatGuardrails(
                new LlmExternalChatInspector(transport, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false)),
                events::add);

        private Fixture(AnalyzerResponse response) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/analyze", exchange -> {
                try (exchange) {
                    var node = OpenAiChatJson.object(exchange.getRequestBody().readAllBytes());
                    requests.add(new Request(
                            exchange.getRequestMethod(),
                            exchange.getRequestHeaders().getFirst("Authorization"),
                            node));
                    response.respond(exchange, node);
                }
            });
            server.start();
        }

        private String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/analyze";
        }

        private LlmExternalChatInspector.Config config(
                LlmChatGuardrails.Direction direction, LlmChatGuardrails.Mode mode, LlmChatGuardrails.Action action) {
            return new LlmExternalChatInspector.Config(
                    url(), direction, mode, action, "en", List.of("EMAIL_ADDRESS"), 2000);
        }

        @Override
        public void close() {
            server.stop(0);
            transport.close();
        }
    }

    private static final class Sink implements GatewayStreamSink {
        private boolean open = true;
        private final List<String> frames = new ArrayList<>();

        @Override
        public void write(byte[] frame) {
            frames.add(new String(frame, StandardCharsets.UTF_8));
        }

        @Override
        public boolean isOpen() {
            return open;
        }
    }
}
