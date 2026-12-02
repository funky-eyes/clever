package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GeminiGenerateRequestContractTest {
    private static final String TEXT = """
            "contents":[{"parts":[{"text":"hello"}]}]
            """;

    @Test
    void mapsSupportedGenerationControlsAndRejectsUnsupportedOnes() {
        var chat = generate(
                TEXT
                        + """
            ,"systemInstruction":{"role":"system","parts":[{"text":"Be brief"}]},
            "generationConfig":{"candidateCount":1,"responseMimeType":"text/plain","temperature":0.4,
                "topP":0.6,"maxOutputTokens":32,"stopSequences":["END"],"frequencyPenalty":0.25,"presencePenalty":-0.2}
            """);
        assertThat(chat.path("temperature").doubleValue()).isEqualTo(0.4);
        assertThat(chat.path("top_p").doubleValue()).isEqualTo(0.6);
        assertThat(chat.path("max_completion_tokens").intValue()).isEqualTo(32);
        assertThat(chat.at("/stop/0").stringValue(null)).isEqualTo("END");
        assertThat(chat.path("frequency_penalty").doubleValue()).isEqualTo(0.25);
        assertThat(chat.path("presence_penalty").doubleValue()).isEqualTo(-0.2);
        assertThat(chat.at("/messages/0/role").stringValue(null)).isEqualTo("system");
        assertThat(chat.at("/messages/0/content/0/text").stringValue(null)).isEqualTo("Be brief");

        rejected(TEXT + ",\"generationConfig\":{\"candidateCount\":2}", "candidateCount");
        rejected(TEXT + ",\"generationConfig\":{\"responseMimeType\":\"application/json\"}", "responseMimeType");
        rejected(TEXT + ",\"generationConfig\":{\"stopSequences\":[]}", "stopSequences");
        rejected(TEXT + ",\"generationConfig\":{\"responseModalities\":[\"AUDIO\"]}", "generationConfig");
        rejected(
                TEXT + ",\"systemInstruction\":{\"role\":\"model\",\"parts\":[{\"text\":\"Instructions\"}]}",
                "systemInstruction");
    }

    @Test
    void normalizesLegacyNestedSchemasAndPreservesJsonSchemasWithLocalReferences() {
        var chat = generate(
                TEXT
                        + """
            ,"tools":[{"functionDeclarations":[
              {"name":"calendar","description":"Look up availability","parameters":{
                "type":"OBJECT","additionalProperties":false,
                "required":["dates"],"properties":{"dates":{"type":"ARRAY","minItems":"1","maxItems":4,
                  "items":{"anyOf":[{"type":"STRING","minLength":"2","maxLength":16},{"type":"NULL"}]}}}
              }},
              {"name":"search","parametersJsonSchema":{"type":"object","properties":{"city":{"$ref":"#/$defs/City"}},
                "$defs":{"City":{"type":"string","enum":["东京","杭州"]}}}}
            ]}]
            """);
        var oldSchema = chat.at("/tools/0/function/parameters");
        assertThat(chat.at("/tools/0/function/description").stringValue(null)).isEqualTo("Look up availability");
        assertThat(oldSchema.path("additionalProperties").booleanValue()).isFalse();
        var dates = oldSchema.at("/properties/dates");
        assertThat(dates.path("type").stringValue(null)).isEqualTo("array");
        assertThat(dates.path("minItems").intValue()).isEqualTo(1);
        assertThat(dates.path("maxItems").intValue()).isEqualTo(4);
        assertThat(dates.at("/items/anyOf/0/minLength").intValue()).isEqualTo(2);
        assertThat(dates.at("/items/anyOf/1/type").stringValue(null)).isEqualTo("null");
        var nativeSchema = chat.at("/tools/1/function/parameters");
        assertThat(nativeSchema.at("/properties/city/$ref").stringValue(null)).isEqualTo("#/$defs/City");
        assertThat(nativeSchema.at("/$defs/City/enum/0").stringValue(null)).isEqualTo("东京");

        for (var invalid : List.of(
                "{\"type\":\"UNKNOWN\"}",
                "{\"type\":\"STRING\"}",
                "{\"type\":\"OBJECT\",\"properties\":[]}",
                "{\"type\":\"OBJECT\",\"anyOf\":[]}",
                "{\"type\":\"OBJECT\",\"maxItems\":\"-1\"}",
                "{\"type\":\"OBJECT\",\"minLength\":true}",
                "{\"type\":\"OBJECT\",\"nullable\":true}")) {
            rejected(declaration("\"parameters\":" + invalid), "tools");
        }
        for (var invalid : List.of(
                "[]",
                "{\"type\":\"array\"}",
                "{\"type\":\"object\",\"$id\":\"fixture\"}",
                "{\"properties\":{\"data\":{\"$ref\":\"https://example.org/schema\"}}}",
                "{\"allOf\":[" + "{\"properties\":{\"deep\":".repeat(25) + "{}" + "}}".repeat(25) + "]}")) {
            rejected(declaration("\"parametersJsonSchema\":" + invalid), "tools");
        }
    }

    @Test
    void requiresConfiguredFunctionSelectionsAndUniqueDefinitions() {
        var functions = declaration("\"description\":\"fixture\"");
        for (var selection : List.of("AUTO", "NONE", "ANY")) {
            var body = generate(
                    functions + ",\"toolConfig\":{\"functionCallingConfig\":{\"mode\":\"" + selection + "\"}}");
            assertThat(body.path("tool_choice").stringValue(null))
                    .isEqualTo(
                            switch (selection) {
                                case "AUTO" -> "auto";
                                case "NONE" -> "none";
                                default -> "required";
                            });
        }
        for (var invalid : List.of(
                "{\"mode\":\"VALIDATED\"}",
                "{\"mode\":null}",
                "{}",
                "{\"mode\":\"AUTO\",\"allowedFunctionNames\":[\"lookup\"]}",
                "{\"mode\":\"ANY\",\"allowedFunctionNames\":[\"unknown\"]}",
                "{\"mode\":\"ANY\",\"allowedFunctionNames\":[\"lookup\",\"other\"]}",
                "{\"mode\":\"ANY\",\"allowedFunctionNames\":\"lookup\"}")) {
            rejected(functions + ",\"toolConfig\":{\"functionCallingConfig\":" + invalid + "}", "toolConfig");
        }
        rejected(TEXT + ",\"toolConfig\":{\"functionCallingConfig\":{\"mode\":\"ANY\"}}", "toolConfig");
        rejected(
                TEXT + ",\"tools\":[{\"functionDeclarations\":[{\"name\":\"lookup\"},{\"name\":\"lookup\"}]}]",
                "tools");
        rejected(TEXT + ",\"tools\":[{\"functionDeclarations\":[]}]", "tools");
        rejected(TEXT + ",\"tools\":[{\"googleSearch\":{}}]", "tools");
        rejected(TEXT + ",\"tools\":[]", "tools");
        rejected(declaration("\"description\":33"), "tools");
        rejected(declaration("\"parameters\":{},\"parametersJsonSchema\":{}"), "tools");
    }

    @Test
    void associatesOmittedIdsAndRejectsUnresolvedAndMalformedConversationTurns() {
        var modelTurn = """
            {"role":"model","parts":[{"functionCall":{"name":"lookup"}}]}
            """;
        var toolTurn =
                """
            {"role":"user","parts":[{"functionResponse":{"name":"lookup","response":{"ready":true}}}]}
            """;
        var chat = generate("\"contents\":[{\"parts\":[{\"text\":\"lookup\"}]}," + modelTurn + "," + toolTurn + "]");
        var call = chat.at("/messages/1/tool_calls/0");
        assertThat(call.path("id").stringValue(null))
                .isEqualTo(chat.at("/messages/2/tool_call_id").stringValue(null));
        assertThat(call.at("/function/arguments").stringValue(null)).isEqualTo("{}");
        assertThat(chat.at("/messages/2/content").stringValue(null)).isEqualTo("{\"ready\":true}");
        rejected("\"contents\":[" + modelTurn + "]", "contents");
        rejected("\"contents\":[" + modelTurn + "," + modelTurn + "," + toolTurn + "]", "contents");
        rejected("\"contents\":[" + toolTurn.replace("\"user\"", "\"tool\"") + "]", "contents");
        rejected("\"contents\":[" + modelTurn + "," + toolTurn.replace("{\"ready\":true}", "[]") + "]", "contents");
        rejected("\"contents\":[{\"role\":false,\"parts\":[{\"text\":\"hello\"}]}]", "contents");
        rejected("\"contents\":[{\"role\":\"assistant\",\"parts\":[{\"text\":\"hello\"}]}]", "contents");
        rejected(
                "\"contents\":[{\"role\":\"model\",\"parts\":[{\"functionCall\":{\"name\":\"lookup\"}},{\"text\":\"out of order\"}]}]",
                "contents");
        rejected(
                "\"contents\":[" + modelTurn.replace("\"name\":\"lookup\"", "\"name\":\"lookup\",\"id\":\"bad\\nID\"")
                        + "]",
                "contents");
    }

    private static String declaration(String attributes) {
        return TEXT + ",\"tools\":[{\"functionDeclarations\":[{\"name\":\"lookup\"," + attributes + "}]}]";
    }

    private static ObjectNode generate(String fields) {
        return OpenAiChatJson.request(GeminiGenerateRequest.translate(object(fields), "alias", false, 65536));
    }

    private static ObjectNode object(String fields) {
        return OpenAiChatJson.requestObject(("{" + fields + "}").getBytes(StandardCharsets.UTF_8));
    }

    private static void rejected(String fields, String param) {
        assertThatThrownBy(() -> generate(fields)).isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> {
            assertThat(failure.status).isEqualTo(400);
            assertThat(failure.param).isEqualTo(param);
        });
    }
}
