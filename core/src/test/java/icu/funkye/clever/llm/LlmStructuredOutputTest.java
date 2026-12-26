package icu.funkye.clever.llm;

import icu.funkye.clever.routing.RequestAbortSignal;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmStructuredOutputTest {
    private static final String SCHEMA =
            """
            {"type":"object","properties":{
              "name":{"type":"string"},
              "nickname":{"type":"string"},
              "nested":{"type":"array","items":{"type":["object","null"],"properties":{"age":{"type":"integer"}}}}
            },"required":["name"]}
            """;
    private static final String CHAT =
            """
            {"model":"alias","messages":[{"role":"user","content":"Return JSON"}],
             "max_completion_tokens":64,"response_format":{"type":"json_schema","json_schema":{
             "name":"person","description":"Profile","schema":%s,"strict":true}}}
            """;
    private static final String CLAUDE = "anthropic.claude-sonnet-4-5-20250929-v1:0";
    private static final String NOVA = "amazon.nova-pro-v1:0";

    private static ObjectNode chat(String schema) {
        return OpenAiChatJson.request(CHAT.formatted(schema).getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void vertexUsesJsonMimeAndTheOriginalSchemaOnlyWhenProvided() {
        var input = chat(SCHEMA);
        var before = input.deepCopy();
        var wire = VertexGeminiWire.request(input, false, false);
        var config = wire.path("generationConfig");
        assertThat(config.path("responseMimeType").textValue()).isEqualTo("application/json");
        assertThat(config.get("responseJsonSchema")).isEqualTo(before.at("/response_format/json_schema/schema"));
        assertThat(config.has("responseSchema")).isFalse();
        assertThat(config.path("maxOutputTokens").intValue()).isEqualTo(64);
        assertThat(wire.has("response_format")).isFalse();
        assertThat(input).isEqualTo(before);
        for (String mode : List.of("json_object", "text")) {
            input.putObject("response_format").put("type", mode);
            var options = VertexGeminiWire.request(input, true, true).path("generationConfig");
            assertThat(options.has("responseJsonSchema")).isFalse();
            assertThat(options.has("responseMimeType")).isEqualTo(mode.equals("json_object"));
        }
    }

    @Test
    void converseCarriesTheNamedSchemaAsAStringAndSealsOnlyClaudeObjects() throws Exception {
        var input = chat(SCHEMA);
        var before = input.deepCopy();
        for (String model : List.of(
                NOVA,
                "qwen.qwen3-next-80b-a3b",
                "mistral.mistral-large-3-675b-instruct",
                CLAUDE,
                "global." + CLAUDE,
                "anthropic.claude-3-5-sonnet-20240620-v1:0")) {
            for (boolean streaming : List.of(true, false)) {
                var wire = converse(input.deepCopy().put("stream", streaming), model);
                JsonNode schema;
                if (!streaming && model.contains("anthropic.")) {
                    assertThat(wire.at("/output_config/format/type").stringValue(""))
                            .isEqualTo("json_schema");
                    schema = wire.at("/output_config/format/schema");
                    assertThat(wire.at("/anthropic_version").textValue()).isEqualTo("bedrock-2023-05-31");
                    assertThat(wire.path("max_tokens").intValue()).isEqualTo(64);
                    assertThat(wire.propertyNames()).doesNotContain("model", "stream", "outputConfig", "tools");
                } else {
                    assertThat(wire.at("/outputConfig/textFormat/type").textValue())
                            .isEqualTo("json_schema");
                    var json = wire.at("/outputConfig/textFormat/structure/jsonSchema");
                    assertThat(json.path("name").textValue()).isEqualTo("person");
                    assertThat(json.path("description").textValue()).isEqualTo("Profile");
                    schema = JSON.readTree(json.get("schema").textValue());
                }
                var expected = before.at("/response_format/json_schema/schema").deepCopy();
                if (model.contains("anthropic.")) {
                    ((ObjectNode) expected).put("additionalProperties", false);
                    ((ObjectNode) expected.at("/properties/nested/items")).put("additionalProperties", false);
                }
                assertThat(schema).isEqualTo(expected);
                assertThat(wire.has("response_format")).isFalse();
                assertThat(wire.has("toolConfig")).isFalse();
            }
        }
        ((ObjectNode) input.at("/response_format/json_schema")).remove("description");
        assertThat(converse(input, NOVA)
                        .at("/outputConfig/textFormat/structure/jsonSchema")
                        .has("description"))
                .isFalse();
    }

    private static JsonNode converse(ObjectNode input, String model) throws Exception {
        var before = input.deepCopy();
        var target = new LlmRegistry.Model(
                "model", LlmRegistry.PLATFORM, "alias", "provider", model, true, 0, LlmRegistry.Capability.CHAT);
        var request = new BedrockLlm()
                .prepare(
                        input,
                        null,
                        target,
                        URI.create("http://127.0.0.1:1234/fixture"),
                        """
            {"region":"us-east-1","access_key_id":"AKIAIOSFODNN7EXAMPLE",
             "secret_access_key":"wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY"}
            """,
                        null,
                        System.nanoTime() + Duration.ofSeconds(3).toNanos(),
                        RequestAbortSignal.NONE,
                        () -> {});
        assertThat(input).isEqualTo(before);
        return JSON.readTree(request.body());
    }

    @Test
    void closesNestedSchemaPositionsOnlyAndPreservesOptionalProperties() throws Exception {
        var input = chat(
                """
                {"$schema":"https://json-schema.org/draft/2020-12/schema","title":"current","description":"fixture",
                 "properties":{"type":{"type":["null","string"],"enum":["object",null]},"age":{"$ref":"#/$defs/profile"}},
                 "$defs":{"profile":{"type":"object","additionalProperties":false,
                  "properties":{"optional":{"anyOf":[{"type":["null","object"]},{"const":{"type":"object"}}]}}}},
                 "definitions":{"other":{"type":"object"}}}
                """);
        var result = converse(input, "us." + CLAUDE).at("/output_config/format/schema");
        for (var path :
                List.of("", "/$defs/profile", "/$defs/profile/properties/optional/anyOf/0", "/definitions/other")) {
            assertThat(result.at(path + "/additionalProperties")).isEqualTo(JSON.readTree("false"));
            assertThat(result.at(path).has("required")).isFalse();
        }
        assertThat(result.at("/properties/type"))
                .isEqualTo(input.at("/response_format/json_schema/schema/properties/type"));
        assertThat(result.at("/$defs/profile/properties/optional/anyOf/1/const").has("additionalProperties"))
                .isFalse();
    }

    @Test
    void rejectsExplicitlyOpenObjectsBadSchemaPositionsAndUnsupportedClaudeConstraints() {
        for (String schema : List.of(
                """
                {"type":"object","additionalProperties":true}
                """,
                """
                {"additionalProperties":true}
                """,
                """
                {"type":"object","additionalProperties":{"type":"integer"}}
                """,
                """
                {"type":"string","pattern":"^yes$"}
                """,
                """
                {"anyOf":{}}
                """,
                """
                {"properties":[]}
                """,
                """
                {"type":"array","items":false}
                """,
                "{\"items\":".repeat(65) + "{}" + "}".repeat(65))) {
            var body = chat(schema);
            assertThat(new BedrockLlm().supportsRequest(body, null, CLAUDE))
                    .as(schema)
                    .isFalse();
        }
    }

    @Test
    void bufferedClaudeKeepsBedrockMediaAndHistoryRestrictions() {
        var provider = new BedrockLlm();
        for (String message : List.of(
                """
                {"role":"user","content":[{"type":"image_url","image_url":{"url":"https://example.invalid/file.png"}}]}
                """,
                """
                {"role":"user","content":"hello"},{"role":"assistant","content":"answer","reasoning_content":"private"}
                """)) {
            var body = OpenAiChatJson.request(CHAT.formatted(SCHEMA)
                    .replace("{\"role\":\"user\",\"content\":\"Return JSON\"}", message)
                    .getBytes(StandardCharsets.UTF_8));
            assertThat(provider.supportsRequest(body, null, CLAUDE)).isFalse();
        }
    }

    @Test
    void preflightMatchesOnlyTheIntendedModelsAndOutputModes() throws Exception {
        var body = chat(SCHEMA);
        assertThat(LlmStructuredOutput.translated("vertex", "gemini-2.5-flash", body))
                .isTrue();
        assertThat(LlmStructuredOutput.translated("vertex", "claude-sonnet-4-6@default", body))
                .isFalse();
        assertThat(LlmStructuredOutput.translated("anthropic", CLAUDE, body)).isFalse();
        assertThat(LlmStructuredOutput.translated("bedrock", null, body)).isFalse();
        assertThat(LlmStructuredOutput.translated(
                        "bedrock", "arn:aws:bedrock:us-east-1:123456789012:custom-model/" + NOVA, body))
                .isFalse();
        assertThat(LlmStructuredOutput.translated(
                        "bedrock", "arn:aws:bedrock:us-east-1:123456789012:inference-profile/us." + NOVA, body))
                .isTrue();
        body.putObject("response_format").put("type", "json_object");
        assertThat(LlmStructuredOutput.translated("vertex", "gemini-2.5-flash", body))
                .isTrue();
        assertThat(LlmStructuredOutput.translated("bedrock", NOVA, body)).isFalse();
        assertThat(new BedrockLlm().supportsRequest(body, null, NOVA)).isFalse();
        body.putObject("response_format").put("type", "text");
        assertThat(LlmStructuredOutput.translated("vertex", "gemini-2.5-flash", body))
                .isFalse();
        assertThat(converse(body, NOVA).has("outputConfig")).isFalse();
        body.remove("response_format");
        assertThat(converse(body, NOVA).has("outputConfig")).isFalse();
        assertThat(VertexGeminiWire.request(body, true, true)
                        .path("generationConfig")
                        .has("responseMimeType"))
                .isFalse();
    }

    @Test
    void rejectsAnErrorAlongsideAPlausibleConverseReply() {
        String envelope =
                """
                {"stopReason":"end_turn","output":{"message":{"role":"assistant","content":[{"text":"hello"}]}},
                 "usage":{"inputTokens":3,"outputTokens":1,"totalTokens":4},"error":%s}
                """;
        assertThat(BedrockConverse.response(envelope.formatted("null").getBytes(StandardCharsets.UTF_8), false)
                        .at("/choices/0/message/content")
                        .textValue())
                .isEqualTo("hello");
        assertThatThrownBy(() ->
                        BedrockConverse.response(envelope.formatted("{}").getBytes(StandardCharsets.UTF_8), false))
                .isInstanceOfSatisfying(
                        OpenAiApi.Failure.class, e -> assertThat(e.status).isEqualTo(502));
    }

    @Test
    void malformedFormatsAreNotForwardedByDirectTranslatorCalls() {
        for (String contents : List.of(
                "{\"type\":\"unknown\"}",
                "{\"type\":\"json_schema\"}",
                "{\"type\":\"json_schema\",\"json_schema\":{\"name\":\"person\",\"schema\":[]}}")) {
            var format = JSON.readTree(contents);
            assertThatThrownBy(() -> LlmStructuredOutput.gemini(format, JSON.createObjectNode()))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.param)
                            .isEqualTo("response_format"));
            assertThatThrownBy(() -> LlmStructuredOutput.converse(format, NOVA, JSON.createObjectNode()))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.param)
                            .isEqualTo("response_format"));
        }
    }

    @Test
    void translatedRequestsNeverDropReasoningOrLogProbabilities() {
        for (String key : List.of("reasoning_effort", "logprobs")) {
            var input = chat(SCHEMA);
            if (key.equals("logprobs")) input.put(key, true);
            else input.put(key, "high");
            assertThatThrownBy(() -> VertexGeminiWire.request(input, true, true))
                    .isInstanceOf(OpenAiApi.Failure.class);
            assertThat(new BedrockLlm().supportsRequest(input, null, NOVA)).isFalse();
        }
        assertThat(new BedrockLlm().supportsRequest(chat(SCHEMA), null, "unverified.publisher-v1:0"))
                .isFalse();
        assertThat(new BedrockLlm()
                        .supportsRequest(
                                chat(SCHEMA.replace(
                                        "\"type\":\"object\"", "\"type\":\"object\",\"additionalProperties\":true")),
                                null,
                                CLAUDE))
                .isFalse();
    }
}
