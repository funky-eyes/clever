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

    private static LlmChatGuardrails.Policy detector(String kind, String action) {
        var node = OpenAiChatJson.JSON.createObjectNode().put("mode", "enforce");
        node.putArray("rules")
                .addObject()
                .put("direction", "both")
                .put("action", action)
                .put("pii", kind);
        return LlmChatGuardrails.Policy.parse(node);
    }

    @Test
    void validatesLocalDetectorsAndRoundTripsOnlyTheRequestedNames() {
        // Synthetic data only. No real identity, account, service credential or private key is used.
        var samples = Map.of(
                "email", "qa+no-reply@example.invalid",
                "china_mobile", "13900000000",
                "china_id_card", "000000000000000001",
                "bank_card", "4111 1111 1111 1111",
                "us_ssn", "000-00-0000",
                "ip_address", "192.0.2.47",
                "api_key", "sk-" + "a".repeat(24),
                "jwt", "eyJ" + "a".repeat(9) + ".bbbbbbbb.cccccccc",
                "private_key", "-----BEGIN PRIVATE KEY-----\nfixture\n-----END PRIVATE KEY-----");
        samples.forEach((kind, value) -> {
            var policy = detector(kind, "redact");
            var json = policy.toJson();
            assertThat(json.at("/rules/0/pii").asText()).isEqualTo(kind);
            assertThat(json.at("/rules/0").has("regex")).isFalse();
            var loaded = LlmChatGuardrails.Policy.parse(json);
            assertThat(loaded.toJson()).isEqualTo(json);
            var body = chat("日" + value + " and " + value + "本");
            assertThat(guardrails.inspectInput(loaded, body)).as(kind).isTrue();
            assertThat(body.at("/messages/0/content").asText()).as(kind).isEqualTo("日[REDACTED] and [REDACTED]本");
            assertThatThrownBy(() -> guardrails.inspectInput(detector(kind, "block"), chat(value)))
                    .isInstanceOfSatisfying(
                            OpenAiApi.Failure.class, e -> assertThat(e.status).isEqualTo(422));
        });
    }

    @Test
    void checksumDetectorsSkipInvalidNumbersWithoutMissingLaterCandidates() {
        var id = detector("china_id_card", "redact");
        var bad = "000000000000000002";
        var input = chat(bad + " 000000000000000001");
        assertThat(guardrails.inspectInput(id, input)).isTrue();
        assertThat(input.at("/messages/0/content").asText()).isEqualTo(bad + " [REDACTED]");
        var card = detector("bank_card", "redact");
        for (String valid :
                List.of("4111111111111111", "4111-1111-1111-1111", "3782 822463 10005", "4111 1111 1111 1111 123")) {
            var body = chat("2026 " + valid);
            assertThat(guardrails.inspectInput(card, body)).isTrue();
            assertThat(body.at("/messages/0/content").asText()).isEqualTo("2026 [REDACTED]");
        }
        for (var invalid : List.of(
                "4111111111111112",
                "4111-1111-1111-1112",
                "4111 1111 1111 1112 123",
                "4111111111111111123",
                "a4111111111111111")) {
            assertThat(guardrails.inspectInput(card, chat(invalid))).isFalse();
        }
        assertThat(guardrails.inspectInput(detector("china_mobile", "block"), chat("id13900000000z")))
                .isFalse();
        assertThat(guardrails.inspectInput(detector("ip_address", "block"), chat("256.0.2.1")))
                .isFalse();
    }

    @Test
    void explicitFirstCapturePreservesContextAndSkipsBranchesWithoutTheGroup() {
        var node = OpenAiChatJson.JSON.createObjectNode().put("mode", "enforce");
        var rule = node.putArray("rules")
                .addObject()
                .put("direction", "input")
                .put("action", "redact")
                .put("regex", "skip|ref=([a-z]+);")
                .put("capture_group", 1);
        var policy = LlmChatGuardrails.Policy.parse(node);
        assertThat(policy.toJson()).isEqualTo(node);
        var input = chat("skip ref=one; ref=two;");
        assertThat(guardrails.inspectInput(policy, input)).isTrue();
        assertThat(input.at("/messages/0/content").asText()).isEqualTo("skip ref=[REDACTED]; ref=[REDACTED];");
        rule.put("action", "block");
        var block = LlmChatGuardrails.Policy.parse(node);
        assertThat(guardrails.inspectInput(block, chat("skip"))).isFalse();
        assertThatThrownBy(() -> guardrails.inspectInput(block, chat("skip ref=deny;")))
                .isInstanceOf(OpenAiApi.Failure.class);
        rule.put("action", "redact").put("regex", "ref=([a-z]*);");
        assertThatThrownBy(() -> guardrails.inspectInput(LlmChatGuardrails.Policy.parse(node), chat("ref=;")))
                .isInstanceOf(OpenAiApi.Failure.class);
        rule.remove("capture_group");
        assertThat(LlmChatGuardrails.Policy.parse(node).toJson()).isEqualTo(node);
        var legacy = chat("ref=one;");
        assertThat(guardrails.inspectInput(LlmChatGuardrails.Policy.parse(node), legacy))
                .isTrue();
        assertThat(legacy.at("/messages/0/content").asText()).isEqualTo("[REDACTED]");
    }

    @Test
    void absentCapturesAtBothEndsAdvanceByCodePointAndTerminate() {
        var node = OpenAiChatJson.JSON.createObjectNode().put("mode", "enforce");
        node.putArray("rules")
                .addObject()
                .put("direction", "input")
                .put("action", "redact")
                .put("regex", "^|ref=([a-z]+);|$")
                .put("capture_group", 1);
        var policy = LlmChatGuardrails.Policy.parse(node);
        var input = chat("🌐ref=ok;");
        assertThat(guardrails.inspectInput(policy, input)).isTrue();
        assertThat(input.at("/messages/0/content").asText()).isEqualTo("🌐ref=[REDACTED];");
        assertThat(guardrails.inspectInput(policy, chat("🌐"))).isFalse();
    }

    @Test
    void reconstructedDetectorsKeepTheirOwnPatternAndCannotSelectCaptures() {
        var original = detector("email", "redact").rules().getFirst();
        assertThat(new LlmChatGuardrails.Rule(
                        BOTH, REDACT, null, null, true, original.regex(), false, original.pii(), false))
                .isEqualTo(original);
        var other = detector("jwt", "redact").rules().getFirst();
        assertThatThrownBy(() -> new LlmChatGuardrails.Rule(
                        INPUT, REDACT, null, null, true, other.regex(), false, original.pii(), false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() ->
                        new LlmChatGuardrails.Rule(INPUT, REDACT, null, null, true, null, false, original.pii(), true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LlmChatGuardrails.Rule(INPUT, REDACT, "x", null, true, null, false, null, true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void detectorRulesRejectAmbiguousMatchersAndInvalidCaptures() {
        for (var suffix : List.of(
                "\"pii\":false",
                "\"pii\":null",
                "\"pii\":\"unknown\"",
                "\"pii\":\"EMAIL\"",
                "\"pii\":\"email\",\"case_sensitive\":false",
                "\"pii\":\"email\",\"join_messages\":false",
                "\"pii\":\"email\",\"regex\":\"x\"",
                "\"pii\":\"email\",\"literal\":\"x\"",
                "\"pii\":\"bank_card\",\"capture_group\":1",
                "\"literal\":\"x\",\"capture_group\":1",
                "\"regex\":\"x\",\"capture_group\":1",
                "\"regex\":\"(x)\",\"capture_group\":2",
                "\"regex\":\"(x)\",\"capture_group\":0",
                "\"regex\":\"(x)\",\"capture_group\":\"1\"",
                "\"regex\":\"(x)\",\"capture_group\":1.25",
                "\"regex\":\"(x)\",\"capture_group\":4294967297")) {
            var node = OpenAiChatJson.JSON.readTree(
                    "{\"mode\":\"enforce\",\"rules\":[{\"direction\":\"input\",\"action\":\"block\"," + suffix + "}]}");
            assertThatThrownBy(() -> LlmChatGuardrails.Policy.parse(node)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void localDetectorCatchesSplitOutputAndRefusesStructuredRewrites() throws Exception {
        var policy = detector("email", "redact");
        var upstream = stream(sink -> {
            sink.write(chunk("content", "Hi test@", false));
            sink.write(chunk("content", "example.invalid!", false));
            sink.write(chunk("content", "", true));
            sink.write(OpenAiStreamChunks.DONE);
        });
        var sink = new Sink();
        guardrails.inspectOutput(policy, upstream).response().stream().produce(sink);
        assertThat(String.join("", sink.frames))
                .contains("Hi [REDACTED]", "!", "[DONE]")
                .doesNotContain("test@", "example.invalid");
        var history = toolHistory("lookup", "{\"id\":\"qa\\u0040example.invalid\"}");
        assertThatThrownBy(() -> guardrails.inspectInput(policy, history)).isInstanceOf(OpenAiApi.Failure.class);
        var observed = new Sink();
        var monitoring = policy.toJson().put("mode", "monitor");
        guardrails.inspectOutput(LlmChatGuardrails.Policy.parse(monitoring), upstream).response().stream()
                .produce(observed);
        assertThat(String.join("", observed.frames)).contains("test@", "example.invalid", "[DONE]");
        assertThat(events).contains(event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.REDACT));
    }

    @Test
    void blocksSensitiveToolArgumentsInInputHistory() {
        var body = OpenAiChatJson.request(
                """
                {"model":"chat","messages":[{"role":"user","content":"hello"},
                 {"role":"assistant","content":null,"tool_calls":[{"id":"call_1","type":"function",
                   "function":{"name":"lookup","arguments":"{\\\"q\\\":\\\"secret\\\"}"}}]},
                 {"role":"tool","tool_call_id":"call_1","content":"done"}]}
                """
                        .getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> guardrails.inspectInput(policy(ENFORCE, INPUT, BLOCK, "secret"), body))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.code)
                        .isEqualTo("guardrail_blocked"));
    }

    @Test
    void inputWindowsPreserveToolIdentityAndBlockStructuredRedaction() {
        var body = toolHistory("lookup", "{\"q\":\"secret\"}");
        var original = body.deepCopy();
        assertThatThrownBy(() -> guardrails.inspectInput(policy(ENFORCE, INPUT, REDACT, "secret"), body))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.code)
                        .isEqualTo("guardrail_blocked"));
        assertThat(body).isEqualTo(original);
        assertThat(guardrails.inspectInput(policy(MONITOR, INPUT, REDACT, "secret"), body))
                .isTrue();
        assertThat(body).isEqualTo(original);

        var latest = LlmChatGuardrails.Policy.parse(
                OpenAiChatJson.JSON.readTree(
                        """
                {"mode":"enforce","input_messages":"latest_turn","rules":[
                 {"direction":"input","action":"block","literal":"secret"}]}
                """));
        assertThat(guardrails.inspectInput(latest, body)).isFalse();
        body.withArray("messages").remove(2);
        assertThatThrownBy(() -> guardrails.inspectInput(latest, body))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.code)
                        .isEqualTo("guardrail_blocked"));

        var name = toolHistory("secret", "{}");
        assertThatThrownBy(() -> guardrails.inspectInput(policy(ENFORCE, INPUT, BLOCK, "secret"), name))
                .isInstanceOf(OpenAiApi.Failure.class);
        var multilingual = toolHistory("lookup", "{\"q\":\"私密\"}");
        assertThatThrownBy(() -> guardrails.inspectInput(policy(ENFORCE, INPUT, BLOCK, "私密"), multilingual))
                .isInstanceOf(OpenAiApi.Failure.class);
        var identifiers = toolHistory("lookup", "{}");
        ((tools.jackson.databind.node.ObjectNode) identifiers.at("/messages/1/tool_calls/0")).put("id", "secret");
        ((tools.jackson.databind.node.ObjectNode) identifiers.at("/messages/2")).put("tool_call_id", "secret");
        assertThat(guardrails.inspectInput(policy(ENFORCE, INPUT, BLOCK, "secret"), identifiers))
                .isFalse();
    }

    @Test
    void joinedInputRedactionCannotRewriteStructuredToolFields() {
        var body = toolHistory("lookup", "{}");
        var original = body.deepCopy();
        var policy = LlmChatGuardrails.Policy.parse(
                OpenAiChatJson.JSON.readTree(
                        """
                {"mode":"enforce","rules":[{"direction":"input","action":"redact",
                  "literal":"hello\\nlookup","join_messages":true}]}
                """));
        assertThatThrownBy(() -> guardrails.inspectInput(policy, body))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.code)
                        .isEqualTo("guardrail_blocked"));
        assertThat(body).isEqualTo(original);
    }

    @Test
    void semanticInputTextsRespectHistoryWindowAndSeparateToolFields() {
        var body = toolHistory("lookup", "{\"q\":\"secret\"}");
        assertThat(LlmChatGuardrails.inputTexts(body, LlmChatGuardrails.InputMessages.ALL))
                .containsExactly("hello", "lookup", "{\"q\":\"secret\"}", "done");
        assertThat(LlmChatGuardrails.inputTexts(body, LlmChatGuardrails.InputMessages.LATEST_TURN))
                .containsExactly("done");
        var assistant = (tools.jackson.databind.node.ObjectNode) body.at("/messages/1");
        var calls = assistant.withArray("tool_calls");
        for (int index = 1; index < LlmSemanticGuardrail.MAX_TEXTS; index++)
            calls.addObject().putObject("function").put("name", "lookup").put("arguments", "{}");
        assertThatThrownBy(() -> LlmChatGuardrails.inputTexts(body, LlmChatGuardrails.InputMessages.ALL))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    void joinedLatestTurnDoesNotInspectEarlierToolCalls() {
        var body = toolHistory("lookup", "{\"q\":\"secret\"}");
        var policy = LlmChatGuardrails.Policy.parse(
                OpenAiChatJson.JSON.readTree(
                        """
                {"mode":"enforce","input_messages":"latest_turn","rules":[
                  {"direction":"input","action":"block","literal":"secret","join_messages":true}]}
                """));
        assertThat(guardrails.inspectInput(policy, body)).isFalse();
        body.withArray("messages").remove(2);
        assertThatThrownBy(() -> guardrails.inspectInput(policy, body)).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void joinedAllChecksLastAssistantAndStillRedactsOrdinaryContent() {
        var body = toolHistory("lookup", "{}");
        body.withArray("messages").remove(2);
        var policy = LlmChatGuardrails.Policy.parse(
                OpenAiChatJson.JSON.readTree(
                        """
                {"mode":"enforce","rules":[
                  {"direction":"input","action":"redact","literal":"hello","join_messages":true}]}
                """));
        assertThat(guardrails.inspectInput(policy, body)).isTrue();
        assertThat(body.at("/messages/0/content").asText()).isEqualTo("[REDACTED]");
        assertThat(body.at("/messages/1/tool_calls/0/function/name").asText()).isEqualTo("lookup");
        assertThat(body.at("/messages/1/tool_calls/0/function/arguments").asText())
                .isEqualTo("{}");

        var blocked = toolHistory("secret", "{}");
        blocked.withArray("messages").remove(2);
        var blockPolicy = LlmChatGuardrails.Policy.parse(
                OpenAiChatJson.JSON.readTree(
                        """
                {"mode":"enforce","rules":[
                  {"direction":"input","action":"block","literal":"secret","join_messages":true}]}
                """));
        assertThatThrownBy(() -> guardrails.inspectInput(blockPolicy, blocked)).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void blocksToolCallArgumentsInBufferedOutput() {
        var provider = GatewayResponse.json(
                200,
                """
                {"object":"chat.completion","choices":[{"message":{"role":"assistant","content":null,
                  "tool_calls":[{"id":"call_1","type":"function","function":{"name":"lookup","arguments":"secret"}}]},
                  "finish_reason":"tool_calls"}]}
                """);
        assertThatThrownBy(() -> guardrails.inspectOutput(policy(ENFORCE, OUTPUT, BLOCK, "secret"), provider))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> {
                    assertThat(failure.code).isEqualTo("guardrail_blocked");
                    assertThat(failure).hasMessageNotContaining("secret");
                });
    }

    @Test
    void blocksFragmentedToolArgumentsBeforeStreamDelivery() throws Exception {
        var output = new Sink();
        var provider = stream(sink -> {
            sink.write(toolChunk(0, "sec", false));
            sink.write(toolChunk(0, "ret", true));
            sink.write(OpenAiStreamChunks.DONE);
        });
        guardrails.inspectOutput(policy(ENFORCE, OUTPUT, BLOCK, "secret"), provider).response().stream()
                .produce(output);
        assertThat(output.frames)
                .singleElement()
                .asString()
                .contains("guardrail_blocked")
                .doesNotContain("tool_calls", "sec", "ret", "[DONE]");
    }

    @Test
    void blocksMultilingualToolArgumentsSplitAcrossFrames() throws Exception {
        var output = new Sink();
        var provider = stream(sink -> {
            sink.write(toolChunk(0, "私", false));
            sink.write(toolChunk(0, "密", true));
            sink.write(OpenAiStreamChunks.DONE);
        });
        guardrails.inspectOutput(policy(ENFORCE, OUTPUT, BLOCK, "私密"), provider).response().stream()
                .produce(output);
        assertThat(output.frames)
                .singleElement()
                .asString()
                .contains("guardrail_blocked")
                .doesNotContain("tool_calls");
    }

    @Test
    void handlesStructuredArgumentsAndSeparateToolCalls() throws Exception {
        var body = OpenAiChatJson.JSON.createObjectNode().put("object", "chat.completion");
        var message = body.putArray("choices").addObject().putObject("message");
        var calls = message.putArray("tool_calls");
        calls.addObject().putObject("function").put("arguments", "sec");
        calls.addObject().putObject("function").put("arguments", "ret");
        var safe = GatewayResponse.json(200, body.toString());
        assertThat(guardrails
                        .inspectOutput(policy(ENFORCE, OUTPUT, BLOCK, "secret"), safe)
                        .response())
                .isSameAs(safe);
        calls.addObject().putObject("function").put("arguments", "{\"value\":\"secret\"}");
        var sensitive = GatewayResponse.json(200, body.toString());
        assertThatThrownBy(() -> guardrails.inspectOutput(policy(ENFORCE, OUTPUT, REDACT, "secret"), sensitive))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.code)
                        .isEqualTo("guardrail_blocked"));
        var monitor = guardrails.inspectOutput(policy(MONITOR, OUTPUT, REDACT, "secret"), sensitive);
        assertThat(monitor.response()).isSameAs(sensitive);
        assertThat(events).contains(event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.REDACT));

        var output = new Sink();
        var stream = stream(sink -> {
            sink.write(toolChunk(0, "sec", false));
            sink.write(toolChunk(1, "ret", true));
            sink.write(OpenAiStreamChunks.DONE);
        });
        guardrails.inspectOutput(policy(ENFORCE, OUTPUT, BLOCK, "secret"), stream).response().stream()
                .produce(output);
        assertThat(output.frames).hasSize(3);
        assertThat(String.join("", output.frames)).doesNotContain("guardrail_blocked");
    }

    @Test
    void customMonitorRecordsRewritesAndBlocksSeparatelyWithoutChangingTheStream() throws Exception {
        try (var fixture = new LlmScreeningWireTest.Fixture()) {
            var guard = new LlmChatGuardrails(fixture.inspector, events::add);
            var config = LlmExternalChatInspector.Config.parse(LlmScreeningServiceTest.policy("custom")
                    .put("action", "redact")
                    .put("mode", "monitor"));
            for (var outcome : List.of(LlmChatGuardrails.Outcome.REDACT, LlmChatGuardrails.Outcome.BLOCK)) {
                events.clear();
                fixture.sent.clear();
                fixture.reply = r -> outcome == LlmChatGuardrails.Outcome.BLOCK
                        ? "{\"decision\":\"block\"}"
                        : "{\"decision\":\"rewrite\",\"segments\":[\"replacement\"]}";
                var output = new Sink();
                var first = chunk("content", "ori", false);
                var last = chunk("content", "ginal", true);
                var stream = stream(sink -> {
                    sink.write(first);
                    assertThat(output.frames).hasSize(1);
                    sink.write(last);
                    sink.write(OpenAiStreamChunks.DONE);
                });
                var result = guard.inspectOutput(
                        null,
                        config,
                        "fixture-token",
                        stream,
                        false,
                        LlmScreeningWireTest.Fixture.deadline(),
                        icu.funkye.clever.routing.RequestAbortSignal.NONE);
                assertThat(result.reusable()).isFalse();
                result.response().stream().produce(output);
                assertThat(output.frames)
                        .containsExactly(
                                new String(first, StandardCharsets.UTF_8),
                                new String(last, StandardCharsets.UTF_8),
                                new String(OpenAiStreamChunks.DONE, StandardCharsets.UTF_8));
                assertThat(fixture.sent).hasSize(1);
                assertThat(fixture.sent.getFirst().json().at("/segments/0").asText())
                        .isEqualTo("original");
                assertThat(events).containsExactly(event(OUTPUT, MONITOR, outcome));
            }
        }
    }

    @Test
    void customOutputReplacementIsSubjectToRedactionAndCannotBeCached() throws Exception {
        try (var fixture = new LlmScreeningWireTest.Fixture()) {
            var guard = new LlmChatGuardrails(fixture.inspector, events::add);
            var config = LlmExternalChatInspector.Config.parse(
                    LlmScreeningServiceTest.policy("custom").put("action", "redact"));
            fixture.reply = r -> "{\"decision\":\"rewrite\",\"segments\":[\"secret\"]}";
            var provider = GatewayResponse.json(
                    200,
                    "{\"object\":\"chat.completion\",\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"initial\"}}]}");
            var result = guard.inspectOutput(
                    policy(ENFORCE, OUTPUT, REDACT, "secret"),
                    config,
                    "fixture-token",
                    provider,
                    false,
                    LlmScreeningWireTest.Fixture.deadline(),
                    icu.funkye.clever.routing.RequestAbortSignal.NONE);
            assertThat(result.reusable()).isFalse();
            assertThat(fixture.sent).hasSize(1);
            assertThat(fixture.sent.getFirst().json().at("/segments/0").asText())
                    .isEqualTo("initial");
            assertThat(OpenAiChatJson.object(result.response().body())
                            .at("/choices/0/message/content")
                            .asText())
                    .isEqualTo("[REDACTED]");
        }
    }

    @Test
    void monitorDetectsFragmentedToolArgumentsWithoutHoldingOutput() throws Exception {
        var output = new Sink();
        var stream = stream(sink -> {
            sink.write(toolChunk(0, "sec", false));
            assertThat(output.frames).hasSize(1);
            sink.write(toolChunk(0, "ret", true));
            sink.write(OpenAiStreamChunks.DONE);
        });
        guardrails.inspectOutput(policy(MONITOR, OUTPUT, BLOCK, "secret"), stream).response().stream()
                .produce(output);
        assertThat(output.frames).hasSize(3);
        assertThat(events).containsExactly(event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.BLOCK));
    }

    @Test
    void monitorAppliesRegexToCompleteIndividualToolArguments() throws Exception {
        var output = new Sink();
        var stream = stream(sink -> {
            sink.write(toolChunk(0, "sec", false));
            sink.write(toolChunk(0, "ret", true));
            sink.write(OpenAiStreamChunks.DONE);
        });
        guardrails.inspectOutput(regex("monitor", "output", "block", "sec.et?"), stream).response().stream()
                .produce(output);
        assertThat(output.frames).hasSize(3);
        assertThat(events).containsExactly(event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.BLOCK));
    }

    @Test
    void monitorReportsToolCaptureOverflowWhilePreservingStream() throws Exception {
        var output = new Sink();
        var stream = stream(sink -> {
            sink.write(toolChunk(0, "a".repeat(LlmExternalChatInspector.MAX_TEXT_UNITS + 1), false));
            sink.write(toolChunk(0, "end", true));
            sink.write(OpenAiStreamChunks.DONE);
        });
        guardrails.inspectOutput(regex("monitor", "output", "block", "secret"), stream).response().stream()
                .produce(output);
        assertThat(output.frames).hasSize(3);
        assertThat(events).containsExactly(event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.ERROR));
    }

    @Test
    void monitorReportsTooManyDistinctCapturedToolArguments() throws Exception {
        var output = new Sink();
        var stream = stream(sink -> {
            for (int index = 0; index < 17; index++) sink.write(toolChunk(index, "safe", false));
            sink.write(chunk("content", "done", true));
            sink.write(OpenAiStreamChunks.DONE);
        });
        guardrails.inspectOutput(regex("monitor", "output", "block", "secret"), stream).response().stream()
                .produce(output);
        assertThat(output.frames).hasSize(19);
        assertThat(events).containsExactly(event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.ERROR));
    }

    @Test
    void rejectsInvalidStreamToolShapesAndPermitsIdentityOnlyDeltas() throws Exception {
        var identity = toolChunk(0, "initial", false);
        var parsed = OpenAiChatJson.object(java.util.Arrays.copyOfRange(identity, 6, identity.length - 2));
        var call = (tools.jackson.databind.node.ObjectNode) parsed.at("/choices/0/delta/tool_calls/0");
        call.remove("function");
        var validOutput = new Sink();
        guardrails
                .inspectOutput(policy(ENFORCE, OUTPUT, BLOCK, "secret"), stream(sink -> {
                    sink.write(OpenAiStreamChunks.frame(OpenAiChatJson.JSON.writeValueAsBytes(parsed)));
                    sink.write(chunk("content", "safe", true));
                    sink.write(OpenAiStreamChunks.DONE);
                }))
                .response()
                .stream()
                .produce(validOutput);
        assertThat(validOutput.frames).hasSize(3);
        for (int invalid : List.of(-1, 128)) {
            var output = new Sink();
            guardrails
                    .inspectOutput(policy(ENFORCE, OUTPUT, BLOCK, "secret"), stream(sink -> {
                        sink.write(toolChunk(invalid, "safe", false));
                        sink.write(chunk("content", "safe", true));
                        sink.write(OpenAiStreamChunks.DONE);
                    }))
                    .response()
                    .stream()
                    .produce(output);
            assertThat(output.frames).singleElement().asString().contains("guardrail_unavailable");
        }
        call.remove("index");
        var missingIndex = new Sink();
        guardrails
                .inspectOutput(policy(ENFORCE, OUTPUT, BLOCK, "secret"), stream(sink -> {
                    sink.write(OpenAiStreamChunks.frame(OpenAiChatJson.JSON.writeValueAsBytes(parsed)));
                    sink.write(OpenAiStreamChunks.DONE);
                }))
                .response()
                .stream()
                .produce(missingIndex);
        assertThat(missingIndex.frames).singleElement().asString().contains("guardrail_unavailable");
    }

    @Test
    void rejectsMalformedOrExcessiveToolFieldsWhenEnforcing() {
        for (String calls : List.of("true", "[1]", "[{\"function\":true}]", "[{\"function\":{\"arguments\":2}}]")) {
            var provider = GatewayResponse.json(
                    200, "{\"object\":\"chat.completion\",\"choices\":[{\"message\":{\"tool_calls\":" + calls + "}}]}");
            assertThatThrownBy(() -> guardrails.inspectOutput(policy(ENFORCE, OUTPUT, BLOCK, "secret"), provider))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, error -> assertThat(error.code)
                            .isEqualTo("guardrail_unavailable"));
        }
        var body = OpenAiChatJson.JSON.createObjectNode().put("object", "chat.completion");
        var calls = body.putArray("choices").addObject().putObject("message").putArray("tool_calls");
        for (int i = 0; i < 17; i++) calls.addObject().putObject("function").put("arguments", "valid");
        assertThatThrownBy(() -> guardrails.inspectOutput(
                        policy(ENFORCE, OUTPUT, BLOCK, "secret"), GatewayResponse.json(200, body.toString())))
                .isInstanceOfSatisfying(
                        OpenAiApi.Failure.class, error -> assertThat(error.code).isEqualTo("guardrail_unavailable"));
        for (int i = 17; i < 129; i++) calls.addObject().putObject("function").put("arguments", "valid");
        assertThatThrownBy(() -> guardrails.inspectOutput(
                        policy(ENFORCE, OUTPUT, BLOCK, "secret"), GatewayResponse.json(200, body.toString())))
                .isInstanceOfSatisfying(
                        OpenAiApi.Failure.class, error -> assertThat(error.code).isEqualTo("guardrail_unavailable"));
    }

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
    void heldStreamAcknowledgesProviderErrorForSettlementButRejectsLaterWrites() throws Exception {
        var output = new Sink();
        var accepted = new AtomicInteger();
        var aborts = new AtomicInteger();
        var provider = GatewayResponse.stream(
                200,
                SSE_HEADERS,
                sink -> {
                    sink.write(chunk("content", "private draft", false));
                    sink.write("data: {\"error\":{\"code\":\"upstream_error\",\"message\":\"private detail\"}}\n\n"
                            .getBytes(StandardCharsets.US_ASCII));
                    accepted.incrementAndGet();
                    assertThatThrownBy(() -> sink.write(chunk("content", "late frame", true)))
                            .isInstanceOf(RuntimeException.class);
                    assertThatThrownBy(() -> sink.write(OpenAiStreamChunks.DONE))
                            .isInstanceOf(RuntimeException.class);
                },
                aborts::incrementAndGet);
        guardrails.inspectOutput(policy(ENFORCE, OUTPUT, BLOCK, "secret"), provider).response().stream()
                .produce(output);
        assertThat(accepted).hasValue(1);
        assertThat(aborts).hasValue(1);
        assertThat(output.frames)
                .singleElement()
                .asString()
                .contains("guardrail_unavailable")
                .doesNotContain("private draft", "private detail", "late frame", "upstream_error", "[DONE]");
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

    @Test
    void preservesCaseSensitiveDefaultsAndMasksOverlappingUnicodeCaseInsensitiveMatches() {
        var legacy = policy(ENFORCE, INPUT, BLOCK, "SECRET");
        var input = chat("Secret");
        assertThat(guardrails.inspectInput(legacy, input)).isFalse();

        var folded = LlmChatGuardrails.Policy.parse(
                OpenAiChatJson.JSON.readTree(
                        """
                {"mode":"enforce","rules":[
                  {"direction":"input","action":"redact","literal":"aba","case_sensitive":false},
                  {"direction":"input","action":"redact","literal":"𐐀","case_sensitive":false}]}
                """));
        assertThat(LlmChatGuardrails.Policy.parse(folded.toJson())).isEqualTo(folded);
        input = chat("aBaBa 𐐨 É");
        assertThat(guardrails.inspectInput(folded, input)).isTrue();
        assertThat(input.at("/messages/0/content").asText()).isEqualTo("[REDACTED] [REDACTED] É");
    }

    @Test
    void rejectsUnsupportedRegexAndExcessiveWorkAndFailsClosedForZeroWidthRedaction() {
        for (String pattern : List.of("(?=canary)", "(a)\\1", "((a{8}){8}){8}", "[bad")) {
            assertThatThrownBy(() -> regex("enforce", "input", "block", pattern))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Invalid Chat guardrail policy.");
        }
        assertThatThrownBy(() -> guardrails.inspectInput(regex("enforce", "input", "redact", "^"), chat("x")))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.code)
                        .isEqualTo("guardrail_blocked"));
        assertThatThrownBy(() ->
                        guardrails.inspectInput(regex("enforce", "input", "redact", "a"), chat("a".repeat(20_000))))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.code)
                        .isEqualTo("guardrail_unavailable"));
    }

    @Test
    void regexRecognizesSseMatchesAcrossChunksInEnforceAndMonitorModes() throws Exception {
        var upstream = stream(sink -> {
            sink.write(chunk("content", "item AB", false));
            sink.write(chunk("content", "-123", false));
            sink.write(chunk("content", "", true));
            sink.write(OpenAiStreamChunks.DONE);
        });

        var enforced = new Sink();
        guardrails.inspectOutput(regex("enforce", "output", "redact", "AB-[0-9]{3}$"), upstream).response().stream()
                .produce(enforced);
        assertThat(String.join("", enforced.frames))
                .contains("[REDACTED]", "[DONE]")
                .doesNotContain("AB", "-123");
        var monitored = new Sink();
        guardrails.inspectOutput(regex("monitor", "output", "block", "AB-[0-9]{3}$"), upstream).response().stream()
                .produce(monitored);
        assertThat(String.join("", monitored.frames)).contains("AB", "-123", "[DONE]");
        assertThat(events)
                .containsExactly(
                        event(OUTPUT, ENFORCE, LlmChatGuardrails.Outcome.REDACT),
                        event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.BLOCK));
    }

    @Test
    void scopedSseEnforcementRechecksBeforeReleasingCompletedContent() throws Exception {
        var definitions = LlmGuardrailBindings.parse(
                        """
                {"definitions":[{"id":"rule","local":{"mode":"enforce","rules":[
                  {"direction":"output","action":"block","literal":"forbidden"}]}}],
                 "bindings":[{"guardrail_id":"rule","scope":"deployment"}]}
                """)
                .resolve("model", "team", "caller", List.of());
        var scope = new LlmChatGuardrails.Scope(definitions, null, null);
        var response = stream(sink -> {
            sink.write(chunk("content", "held response", false));
            sink.write(chunk("content", "", true));
            sink.write(OpenAiStreamChunks.DONE);
        });
        var sink = new Sink();
        var inspected = guardrails.inspectOutput(
                null,
                null,
                null,
                response,
                false,
                0,
                icu.funkye.clever.routing.RequestAbortSignal.NONE,
                () -> {
                    throw new java.io.IOException("stale private policy");
                },
                scope);
        inspected.response().stream().produce(sink);
        assertThat(String.join("", sink.frames))
                .contains("guardrail_unavailable")
                .doesNotContain("held response", "stale private policy", "[DONE]");
        assertThat(events).containsExactly(event(OUTPUT, ENFORCE, LlmChatGuardrails.Outcome.ERROR));
    }

    private static LlmChatGuardrails.Policy regex(String mode, String direction, String action, String expression) {
        var node = OpenAiChatJson.JSON.createObjectNode().put("mode", mode);
        node.putArray("rules")
                .addObject()
                .put("direction", direction)
                .put("action", action)
                .put("regex", expression);
        return LlmChatGuardrails.Policy.parse(node);
    }

    private static tools.jackson.databind.node.ObjectNode chat(String text) {
        var body = OpenAiChatJson.JSON.createObjectNode().put("model", "chat");
        body.putArray("messages").addObject().put("role", "user").put("content", text);
        return body;
    }

    private static tools.jackson.databind.node.ObjectNode toolHistory(String name, String arguments) {
        var body = OpenAiChatJson.JSON.createObjectNode().put("model", "chat");
        var messages = body.putArray("messages");
        messages.addObject().put("role", "user").put("content", "hello");
        messages.addObject()
                .put("role", "assistant")
                .putNull("content")
                .putArray("tool_calls")
                .addObject()
                .put("id", "call_1")
                .put("type", "function")
                .putObject("function")
                .put("name", name)
                .put("arguments", arguments);
        messages.addObject().put("role", "tool").put("tool_call_id", "call_1").put("content", "done");
        return OpenAiChatJson.request(OpenAiChatJson.JSON.writeValueAsBytes(body));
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

    private static byte[] toolChunk(int index, String arguments, boolean terminal) {
        var root = OpenAiChatJson.JSON.createObjectNode().put("object", "chat.completion.chunk");
        var choice = root.putArray("choices").addObject().put("index", 0);
        if (terminal) choice.put("finish_reason", "tool_calls");
        else choice.putNull("finish_reason");
        choice.putObject("delta")
                .putArray("tool_calls")
                .addObject()
                .put("index", index)
                .putObject("function")
                .put("arguments", arguments);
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
