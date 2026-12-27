package icu.funkye.clever.llm;

import icu.funkye.clever.routing.RequestAbortSignal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.INPUT;
import static icu.funkye.clever.llm.LlmExternalChatInspector.Config;
import static icu.funkye.clever.llm.LlmScreeningWireTest.Fixture;
import static icu.funkye.clever.llm.LlmScreeningWireTest.prompt;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(25)
class PresidioPipelineTest {
    private static final String KEY = "test-inspector";
    private static final String MASK =
            """
            [{"entity_type":"PERSON","start":1,"end":4,"score":0.75}]
            """;
    private static final String BLOCK =
            """
            [{"entity_type":"EMAIL_ADDRESS","start":0,"end":6,"score":0.99}]
            """;

    static ObjectNode policy() {
        return (ObjectNode)
                JSON.readTree(
                        """
                {"backend":"presidio_pipeline","mode":"enforce","direction":"both","action":"redact",
                 "timeout_ms":2000,"fail_open":false,"output_fail_open":false,
                 "presidio":{"analyzer_url":"https://checks.example.org/first/","anonymizer_url":"https://checks.example.org/second",
                 "entities":[{"type":"PERSON"},{"type":"EMAIL_ADDRESS","action":"block"}],
                 "score_threshold":0.75}}
                """);
    }

    private static ObjectNode with(String field, String value) {
        var root = policy();
        ((ObjectNode) root.get("presidio")).put(field, value);
        return root;
    }

    @Test
    void neverForwardsAnEchoWithOnlyTheSurroundingTextChanged() throws Exception {
        try (var f = new Fixture()) {
            f.reply = s -> s.uri().endsWith("/analyze") ? MASK : "{\"text\":\"masked: Ada\"}";
            f.refused(policy().put("fail_open", true), null, "🙂Ada!");
            f.reply = s -> s.uri().endsWith("/analyze") ? MASK : "{\"text\":\"🙂Ada!\"}";
            f.refused(policy(), null, "🙂Ada!");
            for (String invalid : List.of("{}", "{\"text\":false}", "{\"text\":null}", "{\"text\":[]}")) {
                f.reply = s -> s.uri().endsWith("/analyze") ? MASK : invalid;
                assertThatThrownBy(() -> f.input(policy().put("fail_open", true), null, prompt("🙂Ada!")))
                        .isInstanceOfSatisfying(OpenAiApi.Failure.class, e -> assertThat(e.status)
                                .isEqualTo(503));
            }
        }
    }

    @Test
    void masksLongMatchesWithoutLeavingAnUnreviewedTail() throws Exception {
        try (var f = new Fixture()) {
            f.reply = s ->
                    s.uri().endsWith("/analyze") ? MASK.replace("\"end\":4", "\"end\":514") : "{\"text\":\"🙂***!\"}";
            var body = prompt("🙂" + "a".repeat(513) + "!");
            assertThat(f.input(with("operator", "mask"), null, body)).isTrue();
            assertThat(f.sent.getLast()
                            .json()
                            .at("/anonymizers/DEFAULT/chars_to_mask")
                            .intValue())
                    .isGreaterThanOrEqualTo(513);
        }
    }

    @Test
    void rejectsUnsafeParametersBeforeDispatch() {
        for (var field : List.of("analyzer_url", "anonymizer_url")) {
            for (var url : List.of(
                    "http://checks.example.org",
                    "https://checks.example.org/../x",
                    "https://checks.example.org/p%2Fa",
                    "https://checks.example.org/a//b",
                    "https://checks.example.org/#key"))
                assertThatThrownBy(() -> Config.parse(with(field, url)))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageNotContaining(url);
        }
        for (String value : List.of(
                "null",
                "true",
                "{}",
                "[null]",
                "[{\"type\":\"a\"}]",
                "[{\"type\":\"PERSON\",\"action\":\"allow\"}]",
                "[{\"type\":\"PERSON\",\"unknown\":true}]",
                "[{\"type\":\"A\"},{\"type\":\"A\"}]",
                "[" + "{\"type\":\"A\"},".repeat(32) + "{\"type\":\"B\"}]")) {
            var root = policy();
            ((ObjectNode) root.get("presidio")).set("entities", JSON.readTree(value));
            assertThatThrownBy(() -> Config.parse(root)).isInstanceOf(IllegalArgumentException.class);
        }
        for (var field : List.of("language", "operator", "default_action", "additional", "score_threshold"))
            assertThatThrownBy(() -> Config.parse(with(field, "invalid"))).isInstanceOf(IllegalArgumentException.class);
        for (var number : List.of(-0.01, 1.01)) {
            var root = policy();
            ((ObjectNode) root.get("presidio")).put("score_threshold", number);
            assertThatThrownBy(() -> Config.parse(root)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> Config.parse(policy().putNull("presidio")))
                .isInstanceOf(IllegalArgumentException.class);
        var port = Config.parse(with("anonymizer_url", "https://CHECKS.example.org:443"));
        LlmScreeningClient.validateCredential(port.service(), KEY);
        var otherPort = Config.parse(with("anonymizer_url", "https://checks.example.org:8443"));
        assertThatThrownBy(() -> LlmScreeningClient.validateCredential(otherPort.service(), KEY))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsMalformedBoundsRecognizersAndScoresBeforeAnonymization() throws Exception {
        try (var f = new Fixture()) {
            for (String invalid : List.of(
                    "{}",
                    "[null]",
                    MASK.replace("\"PERSON\"", "false"),
                    MASK.replace("PERSON", "unknown"),
                    MASK.replace("PERSON", "PHONE"),
                    MASK.replace("0.75", "1.01"),
                    MASK.replace("0.75", "true"),
                    MASK.replace("\"start\":1", "\"start\":-1"),
                    MASK.replace("\"end\":4", "\"end\":1"),
                    MASK.replace("\"end\":4", "\"end\":6"),
                    MASK.replace("\"end\":4", "\"end\":4.0"),
                    MASK.replace("\"end\":4", "\"end\":9876543210"),
                    "[" + "{},".repeat(128) + "{}]")) {
                f.reply = s -> invalid;
                assertThatThrownBy(() -> f.blocked(policy(), INPUT, null, "🙂Ada!"))
                        .isInstanceOf(LlmExternalChatInspector.Unavailable.class);
            }
            assertThat(f.sent).allSatisfy(s -> assertThat(s.uri()).endsWith("/analyze"));
            f.reply = s -> "[]";
            assertThat(f.blocked(policy(), INPUT, null, "clean")).isFalse();
        }
    }

    @Test
    void decidesPerEntityBeforeAnonymizationButNeverOverridesGlobalBlock() throws Exception {
        try (var f = new Fixture()) {
            f.reply = s -> MASK;
            f.refused(policy().put("action", "block"), null, "🙂Ada!");
            var config = with("default_action", "block");
            f.refused(config, null, "🙂Ada!");
            var options = (ObjectNode) config.get("presidio");
            options.remove("entities");
            f.refused(config, null, "🙂Ada!");
            assertThat(f.sent).hasSize(3);
            options.putArray("entities").addObject().put("type", "PERSON").put("action", "mask");
            f.reply = s -> s.uri().endsWith("/analyze") ? MASK : "{\"text\":\"🙂hidden!\"}";
            assertThat(f.input(config, null, prompt("🙂Ada!"))).isTrue();
            assertThat(f.sent).hasSize(5);
        }
    }

    @Test
    void persistsOperatorAndOverrideAndBindsBothDestinations() {
        var config = Config.parse(policy());
        assertThat(config.endpoint()).isEqualTo("https://checks.example.org/first/analyze");
        assertThat(config.requiresCredential()).isFalse();
        assertThat(config.usesOperatorEndpoint()).isTrue();
        var view = config.toJson().path("presidio");
        assertThat(view.path("operator").asText()).isEqualTo("replace");
        assertThat(view.path("default_action").asText()).isEqualTo("mask");
        assertThat(view.path("language").asText()).isEqualTo("en");
        assertThat(view.at("/entities/1/action").asText()).isEqualTo("block");
        assertThat(Config.parse(config.toJson())).isEqualTo(config);
        assertThat(Config.parse(with("language", "de")).credentialScope()).isEqualTo(config.credentialScope());
        for (String field : List.of("analyzer_url", "anonymizer_url")) {
            var changed = Config.parse(with(field, "https://elsewhere.example.org/gw"));
            assertThat(changed.credentialScope()).isNotEqualTo(config.credentialScope());
            assertThatThrownBy(() -> LlmScreeningClient.validateCredential(changed.service(), KEY))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining(KEY);
        }
    }

    @Test
    void runsAllAnalyzersBeforeMaskingAndKeepsUnicodeOffsetsAndAuthorizationBoundaries() throws Exception {
        try (var f = new Fixture()) {
            f.reply = sent -> sent.uri().endsWith("/analyze")
                    ? sent.json().path("text").asText().startsWith("🙂") ? MASK : "[]"
                    : "{\"text\":\"🙂<PERSON>!\",\"items\":[{\"entity_type\":\"PERSON\"}]}";
            var body = prompt("🙂Ada!", "clean");
            assertThat(f.input(policy(), KEY, body)).isTrue();
            assertThat(body.at("/messages/0/content").asText()).isEqualTo("🙂<PERSON>!");
            assertThat(body.at("/messages/1/content").asText()).isEqualTo("clean");
            assertThat(f.sent)
                    .extracting(LlmScreeningWireTest.Sent::uri)
                    .containsExactly("/first/analyze", "/first/analyze", "/second/anonymize");
            assertThat(f.sent).allSatisfy(sent -> {
                assertThat(sent.auth()).isEqualTo("Bearer " + KEY);
                assertThat(sent.body()).doesNotContain(KEY, "chat", "user");
            });
            assertThat(f.sent.getFirst().json())
                    .isEqualTo(
                            JSON.readTree(
                                    """
                    {"text":"🙂Ada!","language":"en","entities":["PERSON","EMAIL_ADDRESS"],"score_threshold":0.75}
                    """));
            assertThat(f.sent.getLast().json())
                    .isEqualTo(
                            JSON.readTree(
                                    """
                    {"text":"🙂Ada!","analyzer_results":[{"entity_type":"PERSON","start":1,"end":4,"score":0.75}],
                     "anonymizers":{"DEFAULT":{"type":"replace"}}}
                    """));
            assertThat(f.checks).hasValue(6);
        }
    }

    @Test
    void blocksBeforeAnonymizingAndDoesNotForwardBearerToAnUnrelatedOrigin() throws Exception {
        try (var f = new Fixture()) {
            f.reply = s -> s.body().contains("Ada") ? MASK : BLOCK;
            f.refused(policy(), null, "🙂Ada!", "a@b.co");
            assertThat(f.sent).hasSize(2).allSatisfy(s -> {
                assertThat(s.uri()).isEqualTo("/first/analyze");
                assertThat(s.auth()).isNull();
            });
            f.sent.clear();
            var split = with("anonymizer_url", "https://other.example.org");
            assertThatThrownBy(() -> f.blocked(split, INPUT, KEY, "🙂Ada!"))
                    .isInstanceOf(LlmExternalChatInspector.Unavailable.class);
            assertThat(f.sent).isEmpty();
        }
    }

    @Test
    void joinsSplitOutputBeforeReleasingOnlyTheAnonymizedReply() throws Exception {
        try (var f = new Fixture()) {
            f.reply = sent -> sent.uri().endsWith("/analyze") ? MASK : "{\"text\":\"🙂hidden!\"}";
            var output = f.engine.inspectOutput(
                    null,
                    Config.parse(policy()),
                    null,
                    EscapedArguments.stream(chunk("🙂A", false), chunk("da!", true)),
                    false,
                    Fixture.deadline(),
                    RequestAbortSignal.NONE);
            assertThat(output.reusable()).isFalse();
            var sink = new EscapedArguments.Sink();
            output.response().stream().produce(sink);
            assertThat(String.join("", sink.frames))
                    .contains("hidden!", "[DONE]")
                    .doesNotContain("🙂A", "da!");
            assertThat(f.sent).hasSize(2);
            assertThat(f.sent.getFirst().json().path("text").asText()).isEqualTo("🙂Ada!");
        }
    }

    private static byte[] chunk(String text, boolean last) {
        var root = JSON.createObjectNode().put("object", "chat.completion.chunk");
        var choice = root.putArray("choices").addObject().put("index", 0);
        if (last) choice.put("finish_reason", "stop");
        else choice.putNull("finish_reason");
        choice.putObject("delta").put("content", text);
        return OpenAiStreamChunks.frame(JSON.writeValueAsBytes(root));
    }

    @Test
    void ignoresBlankFieldsAndHonorsPerOperatorWireContracts() throws Exception {
        try (var f = new Fixture()) {
            f.reply = sent -> sent.uri().endsWith("/analyze") ? MASK : "{\"text\":\"🙂***!\"}";
            for (String operator : List.of("mask", "hash", "redact")) {
                var config = with("operator", operator);
                var options = (ObjectNode) config.get("presidio");
                options.remove("score_threshold");
                options.remove("entities");
                assertThat(f.input(config, null, prompt("   ", "🙂Ada!"))).isTrue();
                assertThat(f.sent).hasSize(2);
                assertThat(f.sent.getFirst().json().propertyNames()).containsExactlyInAnyOrder("text", "language");
                var op = f.sent.getLast().json().at("/anonymizers/DEFAULT");
                assertThat(op.path("type").asText()).isEqualTo(operator);
                if (operator.equals("hash"))
                    assertThat(op.path("hash_type").asText()).isEqualTo("sha256");
                if (operator.equals("mask")) {
                    assertThat(op.path("chars_to_mask").intValue()).isEqualTo(512);
                    assertThat(op.path("from_end").isBoolean()).isTrue();
                    assertThat(op.path("from_end").booleanValue()).isFalse();
                    assertThat(op.path("masking_char").asText()).isEqualTo("*");
                }
                f.sent.clear();
            }
        }
    }

    @Test
    void rechecksPermissionBeforeTheAnonymizerAndRejectsASubsequentFailure() throws Exception {
        try (var f = new Fixture()) {
            f.reply = sent -> MASK;
            var changed = new OpenAiApi.Failure(403, "permission_error", "model_access_denied", null, "Denied");
            assertThatThrownBy(() -> f.inspector.inspect(
                            INPUT,
                            Config.parse(policy().put("fail_open", true)),
                            KEY,
                            List.of("🙂Ada!"),
                            Fixture.deadline(),
                            RequestAbortSignal.NONE,
                            () -> {
                                if (f.checks.incrementAndGet() == 3) throw changed;
                            }))
                    .isSameAs(changed);
            assertThat(f.sent).hasSize(1);
        }
    }

    @Test
    void aKnownFindingNeverFailsOpenIfASecondServiceOrAnotherFieldFails() throws Exception {
        try (var f = new Fixture()) {
            var settings = policy().put("fail_open", true);
            f.reply = sent -> sent.uri().endsWith("/analyze") ? MASK : "not JSON";
            var source = prompt("🙂Ada!");
            assertThatThrownBy(() -> f.input(settings, null, source))
                    .isInstanceOfSatisfying(
                            OpenAiApi.Failure.class, e -> assertThat(e.status).isEqualTo(503));
            assertThat(f.sent).hasSize(2);
            assertThat(source.at("/messages/0/content").asText()).isEqualTo("🙂Ada!");
            f.reply = sent -> sent.body().contains("Ada") ? MASK : "bad";
            assertThatThrownBy(() -> f.input(settings, null, prompt("🙂Ada!", "next")))
                    .isInstanceOfSatisfying(
                            OpenAiApi.Failure.class, e -> assertThat(e.status).isEqualTo(503));
            f.reply = sent -> "bad";
            assertThat(f.input(settings, null, prompt("first"))).isTrue();
        }
    }
}
