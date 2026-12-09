package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayBodyStream;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.GatewayStreamSink;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static icu.funkye.clever.llm.LlmChatGuardrails.Action.BLOCK;
import static icu.funkye.clever.llm.LlmChatGuardrails.Action.REDACT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.BOTH;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.INPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.OUTPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode.ENFORCE;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode.MONITOR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmChatGuardrailsTest {
    private static final Map<String, String> SSE_HEADERS = Map.of("content-type", "text/event-stream");

    private final ArrayList<LlmChatGuardrails.Event> events = new ArrayList<>();
    private final LlmChatGuardrails guardrails = new LlmChatGuardrails(events::add);

    @Test
    void validatesStrictBoundedPolicyAndRoundTripsMultilingualLiterals() {
        var policy = LlmChatGuardrails.Policy.parse(
                OpenAiChatJson.JSON.readTree(
                        """
                {"mode":"enforce","rules":[{"direction":"both","action":"redact","literal":"私密😀"}]}
                """));
        assertThat(policy.rules()).containsExactly(new LlmChatGuardrails.Rule(BOTH, REDACT, "私密😀"));
        assertThat(LlmChatGuardrails.Policy.parse(policy.toJson())).isEqualTo(policy);
        for (var invalid : List.of(
                """
                {"mode":"enforce","rules":[]}
                """,
                """
                {"mode":"Enforce","rules":[{"direction":"both","action":"redact","literal":"secret"}]}
                """,
                """
                {"mode":"enforce","rules":[{"direction":"both","action":"redact","literal":"  "}]}
                """,
                """
                {"mode":"enforce","rules":[{"direction":"both","action":"redact","literal":"secret","id":1}]}
                """)) {
            assertThatThrownBy(() -> LlmChatGuardrails.Policy.parse(OpenAiChatJson.JSON.readTree(invalid)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining("secret");
        }
        assertThatThrownBy(() -> new LlmChatGuardrails.Rule(INPUT, BLOCK, "a".repeat(257)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void inputSelectionDefaultsToAllAndRejectsMalformedConfiguration() {
        var definition = policy(ENFORCE, INPUT, BLOCK, "secret").toJson();
        definition.remove("input_messages");
        var legacy = LlmChatGuardrails.Policy.parse(definition);
        assertThat(legacy.toJson().path("input_messages").asText()).isEqualTo("all");
        assertThat(LlmChatGuardrails.Policy.parse(definition.deepCopy().put("input_messages", "all")))
                .isEqualTo(legacy);
        for (var value : List.of("null", "1", "false", "[]", "{}", "\"LATEST_TURN\"", "\"unknown\"")) {
            var malformed = definition.deepCopy();
            malformed.set("input_messages", OpenAiChatJson.JSON.readTree(value));
            assertThatThrownBy(() -> LlmChatGuardrails.Policy.parse(malformed))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() ->
                        LlmChatGuardrails.Policy.parse(definition.deepCopy().put("unexpected", true)))
                .isInstanceOf(IllegalArgumentException.class);
        var body = OpenAiChatJson.request(
                """
                {"model":"chat","messages":[{"role":"system","content":"secret"},{"role":"user","content":"old"},
                  {"role":"assistant","content":"answered"},{"role":"user","content":"fresh"}]}
                """
                        .getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> guardrails.inspectInput(legacy, body)).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void latestTurnMonitoringKeepsContentAndMalformedInputKeepsFailureSemantics() {
        var definition = policy(MONITOR, INPUT, REDACT, "secret").toJson().put("input_messages", "latest_turn");
        var policy = LlmChatGuardrails.Policy.parse(definition);
        var body = OpenAiChatJson.request(
                """
                {"model":"chat","messages":[{"role":"user","content":"secret"},{"role":"assistant","content":"secret prefill"}]}
                """
                        .getBytes(StandardCharsets.UTF_8));
        var original = body.deepCopy();
        assertThat(guardrails.inspectInput(policy, body)).isTrue();
        assertThat(body).isEqualTo(original);
        for (var malformed : List.of("{}", "{\"messages\":[]}", "{\"messages\":[null]}")) {
            var input = OpenAiChatJson.object(malformed.getBytes(StandardCharsets.UTF_8));
            assertThat(guardrails.inspectInput(policy, input)).isTrue();
            var enforce = LlmChatGuardrails.Policy.parse(definition.deepCopy().put("mode", "enforce"));
            assertThatThrownBy(() -> guardrails.inspectInput(enforce, input))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, error -> assertThat(error.code)
                            .isEqualTo("guardrail_unavailable"));
        }
    }

    @Test
    void latestTurnSkipsAnsweredHistoryAndInstructionsWhileRedactingCurrentText() {
        var policy = LlmChatGuardrails.Policy.parse(
                OpenAiChatJson.JSON.readTree(
                        """
                {"mode":"enforce","input_messages":"latest_turn","rules":[
                  {"direction":"both","action":"redact","literal":"secret"}]}
                """));
        var body = OpenAiChatJson.request(
                """
                {"model":"chat","messages":[
                  {"role":"system","content":"secret policy"},
                  {"role":"user","content":"old secret"},
                  {"role":"assistant","content":"answered secret"},
                  {"role":"developer","content":"secret instruction"},
                  {"role":"user","content":[{"type":"text","text":"fresh sec"},{"type":"text","text":"ret"}]},
                  {"role":"tool","tool_call_id":"call-1","content":"tool secret"}]}
                """
                        .getBytes(StandardCharsets.UTF_8));
        assertThat(guardrails.inspectInput(policy, body)).isTrue();
        assertThat(body.at("/messages/0/content").asText()).isEqualTo("secret policy");
        assertThat(body.at("/messages/1/content").asText()).isEqualTo("old secret");
        assertThat(body.at("/messages/2/content").asText()).isEqualTo("answered secret");
        assertThat(body.at("/messages/3/content").asText()).isEqualTo("secret instruction");
        assertThat(body.at("/messages/4/content/0/text").asText()).isEqualTo("fresh [REDACTED]");
        assertThat(body.at("/messages/4/content/1/text").asText()).isEmpty();
        assertThat(body.at("/messages/5/content").asText()).isEqualTo("tool [REDACTED]");
        assertThat(LlmChatGuardrails.Policy.parse(policy.toJson())).isEqualTo(policy);
        var output = guardrails.inspectOutput(
                policy,
                GatewayResponse.json(
                        200, "{\"object\":\"chat.completion\",\"choices\":[{\"message\":{\"content\":\"secret\"}}]}"));
        assertThat(new String(output.response().body(), StandardCharsets.UTF_8)).contains("[REDACTED]");
    }

    @Test
    void latestTurnIncludesPrefillAndIgnoresTrailingInstructionsAsBoundaries() {
        var policy = LlmChatGuardrails.Policy.parse(
                OpenAiChatJson.JSON.readTree(
                        """
                {"mode":"enforce","input_messages":"latest_turn","rules":[
                  {"direction":"input","action":"block","literal":"secret"}]}
                """));
        for (var suffix : List.of(
                "",
                ", {\"role\":\"system\",\"content\":\"policy\"}",
                ", {\"role\":\"developer\",\"content\":\"policy\"}")) {
            var body = OpenAiChatJson.request(
                    ("""
                    {"model":"chat","messages":[{"role":"user","content":"secret"},
                      {"role":"assistant","content":"prefill"}%s]}
                    """
                                    .formatted(suffix))
                            .getBytes(StandardCharsets.UTF_8));
            assertThatThrownBy(() -> guardrails.inspectInput(policy, body))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.code)
                            .isEqualTo("guardrail_blocked"));
        }
        var onlyInstructions = OpenAiChatJson.request(
                """
                {"model":"chat","messages":[{"role":"system","content":"secret"},
                    {"role":"developer","content":"secret"}]}
                """
                        .getBytes(StandardCharsets.UTF_8));
        assertThat(guardrails.inspectInput(policy, onlyInstructions)).isFalse();
        var noAssistant = OpenAiChatJson.request(
                """
                {"model":"chat","messages":[{"role":"user","content":"secret"}]}
                """
                        .getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> guardrails.inspectInput(policy, noAssistant)).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void latestTurnHandlesSingleAndConsecutiveAssistantMessages() {
        var policy = LlmChatGuardrails.Policy.parse(
                policy(ENFORCE, INPUT, BLOCK, "secret").toJson().put("input_messages", "latest_turn"));
        for (var messages : List.of(
                "[{\"role\":\"assistant\",\"content\":\"secret\"}]",
                "[{\"role\":\"assistant\",\"content\":\"old\"},{\"role\":\"assistant\",\"content\":\"secret\"}]",
                "[{\"role\":\"assistant\",\"content\":\"old\"},{\"role\":\"tool\",\"content\":\"secret\"}]")) {
            var body = OpenAiChatJson.object(("{\"messages\":" + messages + "}").getBytes(StandardCharsets.UTF_8));
            assertThatThrownBy(() -> guardrails.inspectInput(policy, body))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.code)
                            .isEqualTo("guardrail_blocked"));
        }
        var consecutive = OpenAiChatJson.request(
                """
                {"model":"chat","messages":[{"role":"assistant","content":"old secret"},
                  {"role":"assistant","content":"clean prefill"},{"role":"developer","content":"secret policy"}]}
                """
                        .getBytes(StandardCharsets.UTF_8));
        assertThat(guardrails.inspectInput(policy, consecutive)).isFalse();
    }

    @Test
    void scansAdjacentTextPartsAndKeepsOtherFieldsAndCaseIntact() {
        var body = OpenAiChatJson.request(
                """
                {"model":"chat","messages":[{"role":"user","content":[
                    {"type":"text","text":"prefix ab"},
                    {"type":"text","text":"cd"},
                    {"type":"image_url","image_url":{"url":"https://example.test/abcdef"}},
                    {"type":"text","text":"ef suffix ABCDEF"}
                ]}]}
                """
                        .getBytes(StandardCharsets.UTF_8));
        var rules = new LlmChatGuardrails.Policy(
                ENFORCE,
                List.of(
                        new LlmChatGuardrails.Rule(INPUT, REDACT, "abc"),
                        new LlmChatGuardrails.Rule(INPUT, REDACT, "cdef"),
                        new LlmChatGuardrails.Rule(OUTPUT, BLOCK, "suffix")));
        assertThat(guardrails.inspectInput(rules, body)).isTrue();
        var parts = body.path("messages").path(0).path("content");
        assertThat(parts.path(0).path("text").stringValue()).isEqualTo("prefix [REDACTED]");
        assertThat(parts.path(1).path("text").stringValue()).isEmpty();
        assertThat(parts.path(2).path("image_url").path("url").stringValue()).endsWith("abcdef");
        assertThat(parts.path(3).path("text").stringValue()).isEqualTo(" suffix ABCDEF");
        assertThat(events).containsExactly(event(INPUT, ENFORCE, LlmChatGuardrails.Outcome.REDACT));
    }

    @Test
    void blockTakesPrecedenceOverOverlappingRedactRuleAndDoesNotExposeLiteral() {
        var body = OpenAiChatJson.request(
                """
                {"model":"chat","messages":[{"role":"user","content":"x confidential z"}]}
                """
                        .getBytes(StandardCharsets.UTF_8));
        var rules = new LlmChatGuardrails.Policy(
                ENFORCE,
                List.of(
                        new LlmChatGuardrails.Rule(INPUT, REDACT, "confiden"),
                        new LlmChatGuardrails.Rule(INPUT, BLOCK, "confidential")));
        assertThatThrownBy(() -> guardrails.inspectInput(rules, body))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> {
                    assertThat(failure.status).isEqualTo(422);
                    assertThat(failure.code).isEqualTo("guardrail_blocked");
                    assertThat(failure).hasMessageNotContaining("confidential");
                });
        assertThat(events).containsExactly(event(INPUT, ENFORCE, LlmChatGuardrails.Outcome.BLOCK));
    }

    @Test
    void bufferedOutputRedactsOverlappingMatchesAndMonitorDisqualifiesUnchangedOutput() {
        var provider = GatewayResponse.json(
                200,
                """
                {"object":"chat.completion","choices":[{"message":{
                    "content":"prefix ababa suffix","reasoning_content":"aba", "refusal":"refusal"
                }}]}
                """);
        var enforce = guardrails.inspectOutput(policy(ENFORCE, OUTPUT, REDACT, "aba"), provider);
        assertThat(enforce.reusable()).isFalse();
        var message = OpenAiChatJson.object(enforce.response().body())
                .path("choices")
                .path(0)
                .path("message");
        assertThat(message.path("content").stringValue()).isEqualTo("prefix [REDACTED] suffix");
        assertThat(message.path("reasoning_content").stringValue()).isEqualTo("[REDACTED]");
        assertThat(message.path("refusal").stringValue()).isEqualTo("refusal");

        var monitor = guardrails.inspectOutput(policy(MONITOR, OUTPUT, BLOCK, "aba"), provider);
        assertThat(monitor.response()).isSameAs(provider);
        assertThat(monitor.reusable()).isFalse();
        assertThat(events)
                .containsExactly(
                        event(OUTPUT, ENFORCE, LlmChatGuardrails.Outcome.REDACT),
                        event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.BLOCK));
    }

    @Test
    void malformedBufferedOutputFailsClosedOnlyInEnforceMode() {
        var provider = GatewayResponse.json(200, "{\"unscannable\":\"sensitive source content\"}");
        assertThatThrownBy(() -> guardrails.inspectOutput(policy(ENFORCE, OUTPUT, BLOCK, "secret"), provider))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> {
                    assertThat(failure.status).isEqualTo(502);
                    assertThat(failure.code).isEqualTo("guardrail_unavailable");
                    assertThat(failure).hasMessageNotContaining("sensitive source content");
                });
        var monitored = guardrails.inspectOutput(policy(MONITOR, OUTPUT, BLOCK, "secret"), provider);
        assertThat(monitored.response()).isSameAs(provider);
        assertThat(monitored.reusable()).isFalse();
        assertThat(events)
                .containsExactly(
                        event(OUTPUT, ENFORCE, LlmChatGuardrails.Outcome.ERROR),
                        event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.ERROR));
    }

    @Test
    void structuredContentMatchBlocksInsteadOfChangingItsSyntax() {
        var body = OpenAiChatJson.JSON.createObjectNode().put("object", "chat.completion");
        body.putArray("choices").addObject().putObject("message").put("content", "{\"secret\":1}");
        var provider = GatewayResponse.json(200, body.toString());
        var policy = policy(ENFORCE, OUTPUT, REDACT, ":");
        assertThatThrownBy(() -> guardrails.inspectOutput(policy, provider, true))
                .isInstanceOfSatisfying(
                        OpenAiApi.Failure.class, error -> assertThat(error.code).isEqualTo("guardrail_blocked"));
    }

    @Test
    void enforceHoldsAllFramesAndMasksAcrossDeltas() throws Exception {
        var output = new Sink();
        var provider = stream(sink -> {
            sink.write(chunk("content", "start sec", false));
            assertThat(output.frames).isEmpty();
            sink.write(chunk("reasoning_content", "unrelated", false));
            sink.write(chunk("content", "ret end", true));
            assertThat(output.frames).isEmpty();
            sink.write(OpenAiStreamChunks.DONE);
            assertThat(output.frames).isEmpty();
        });
        guardrails.inspectOutput(policy(ENFORCE, OUTPUT, REDACT, "secret"), provider).response().stream()
                .produce(output);
        assertThat(output.frames).hasSize(4);
        assertThat(output.frames.get(0)).contains("start [REDACTED]").doesNotContain("start sec");
        assertThat(output.frames.get(1)).contains("unrelated");
        assertThat(output.frames.get(2)).contains("\"content\":\" end\"").doesNotContain("ret end");
        assertThat(output.frames.get(3)).isEqualTo("data: [DONE]\n\n");
        assertThat(events).containsExactly(event(OUTPUT, ENFORCE, LlmChatGuardrails.Outcome.REDACT));
    }

    @Test
    void monitorForwardsImmediatelyAndDetectsFragmentedReasoning() throws Exception {
        var output = new Sink();
        var provider = stream(sink -> {
            sink.write(chunk("reasoning_content", "sec", false));
            assertThat(output.frames).hasSize(1);
            assertThat(events).isEmpty();
            sink.write(chunk("content", "unrelated", false));
            assertThat(output.frames).hasSize(2);
            sink.write(chunk("reasoning_content", "ret", true));
            assertThat(events).containsExactly(event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.BLOCK));
            sink.write(OpenAiStreamChunks.DONE);
        });
        guardrails.inspectOutput(policy(MONITOR, OUTPUT, BLOCK, "secret"), provider).response().stream()
                .produce(output);
        assertThat(output.frames).hasSize(4);
        assertThat(output.frames.get(0)).contains("sec");
        assertThat(output.frames.get(2)).contains("ret");
    }

    @Test
    void enforceEmitsOnlyErrorForBlockedOrIncompleteStreamAndPropagatesAbort() throws Exception {
        var output = new Sink();
        var aborts = new AtomicInteger();
        var policy = policy(ENFORCE, OUTPUT, BLOCK, "secret");
        var blocked = stream(sink -> {
            sink.write(chunk("refusal", "sec", false));
            sink.write(chunk("refusal", "ret", true));
            sink.write(OpenAiStreamChunks.DONE);
        });
        guardrails.inspectOutput(policy, blocked).response().stream().produce(output);
        assertThat(output.frames)
                .singleElement()
                .asString()
                .contains("guardrail_blocked")
                .doesNotContain("sec", "ret", "[DONE]");

        output.frames.clear();
        var incomplete = GatewayResponse.stream(
                200,
                SSE_HEADERS,
                sink -> sink.write(chunk("content", "partial content", false)),
                aborts::incrementAndGet);
        var protectedStream = guardrails.inspectOutput(policy, incomplete).response();
        protectedStream.stream().produce(output);
        assertThat(output.frames)
                .singleElement()
                .asString()
                .contains("guardrail_unavailable")
                .doesNotContain("partial content", "[DONE]");
        assertThat(aborts).hasValue(1);
        protectedStream.abortStream();
        assertThat(aborts).hasValue(2);
    }

    @Test
    void boundRejectsAnExcessiveNumberOfUninspectedFrames() throws Exception {
        var output = new Sink();
        var longStream = stream(sink -> {
            byte[] heartbeat = ": keep-alive\n\n".getBytes(StandardCharsets.US_ASCII);
            for (int i = 0; i <= 4096; i++) sink.write(heartbeat);
        });
        guardrails.inspectOutput(policy(ENFORCE, OUTPUT, BLOCK, "secret"), longStream).response().stream()
                .produce(output);
        assertThat(output.frames)
                .singleElement()
                .asString()
                .contains("guardrail_unavailable")
                .doesNotContain("keep-alive", "[DONE]");
    }

    @Test
    void boundRejectsExcessiveHeldBytesEvenBelowTheFrameLimit() throws Exception {
        var output = new Sink();
        var longStream = stream(sink -> {
            byte[] payload = chunk("content", "still held ".repeat(10_000), false);
            for (int i = 0; i < 10; i++) sink.write(payload);
        });
        guardrails.inspectOutput(policy(ENFORCE, OUTPUT, BLOCK, "secret"), longStream).response().stream()
                .produce(output);
        assertThat(output.frames)
                .singleElement()
                .asString()
                .contains("guardrail_unavailable")
                .doesNotContain("still held", "[DONE]");
    }

    private static GatewayResponse stream(GatewayBodyStream producer) {
        return GatewayResponse.stream(200, SSE_HEADERS, producer);
    }

    private static byte[] chunk(String field, String text, boolean terminal) {
        var root = OpenAiChatJson.JSON.createObjectNode().put("object", "chat.completion.chunk");
        var choice = root.putArray("choices").addObject().put("index", 0);
        if (terminal) choice.put("finish_reason", "stop");
        else choice.putNull("finish_reason");
        choice.putObject("delta").put(field, text);
        return OpenAiStreamChunks.frame(OpenAiChatJson.JSON.writeValueAsBytes(root));
    }

    private static LlmChatGuardrails.Policy policy(
            LlmChatGuardrails.Mode mode,
            LlmChatGuardrails.Direction direction,
            LlmChatGuardrails.Action action,
            String literal) {
        return new LlmChatGuardrails.Policy(mode, List.of(new LlmChatGuardrails.Rule(direction, action, literal)));
    }

    private static LlmChatGuardrails.Event event(
            LlmChatGuardrails.Direction direction, LlmChatGuardrails.Mode mode, LlmChatGuardrails.Outcome outcome) {
        return new LlmChatGuardrails.Event(direction, mode, outcome);
    }

    private static final class Sink implements GatewayStreamSink {
        private final List<String> frames = new ArrayList<>();

        @Override
        public void write(byte[] chunk) {
            frames.add(new String(chunk, StandardCharsets.UTF_8));
        }

        @Override
        public boolean isOpen() {
            return true;
        }
    }
}
