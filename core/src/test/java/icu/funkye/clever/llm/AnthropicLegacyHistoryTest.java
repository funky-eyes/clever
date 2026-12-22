package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;

class AnthropicLegacyHistoryTest {

    private static final URI BASE = URI.create("https://api.anthropic.com");

    private static ObjectNode legacyCall(String name, String arguments) {
        return JSON.createObjectNode().put("name", name).put("arguments", arguments);
    }

    private static ObjectNode parse(ObjectNode input) {
        return AnthropicChat.request(OpenAiChatJson.request(JSON.writeValueAsBytes(input)), "claude-3", BASE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"lookup", "weather"})
    void convertsLegacyHistoryIntoPairedToolUseAndToolResult(String second) {
        ObjectNode input = JSON.createObjectNode().put("model", "claude-3");
        var messages = input.putArray("messages");
        messages.addObject().put("role", "user").put("content", "hi");
        ObjectNode turn1 = messages.addObject().put("role", "assistant");
        turn1.putNull("content");
        turn1.set("function_call", legacyCall("lookup", "{\"q\":1}"));
        messages.addObject().put("role", "function").put("name", "lookup").put("content", "sunny");
        ObjectNode turn2 = messages.addObject().put("role", "assistant");
        turn2.putNull("content");
        turn2.set("function_call", legacyCall(second, "{\"q\":2}"));
        messages.addObject().put("role", "function").put("name", second).put("content", "cloudy");
        var functions = input.putArray("functions");
        functions.addObject().put("name", "lookup");
        functions.addObject().put("name", "weather");

        var validated = OpenAiChatJson.request(JSON.writeValueAsBytes(input));
        var before = validated.deepCopy();
        var nativeBody = AnthropicChat.request(validated, "claude-3", BASE);
        assertThat(validated).isEqualTo(before);

        assertThat(nativeBody.has("messages")).isTrue();
        assertThat(nativeBody.has("tools")).isTrue();
        assertThat(nativeBody.has("tool_choice")).isTrue();
        assertThat(nativeBody.get("tools").size()).isEqualTo(2);

        JsonNode msgs = nativeBody.get("messages");
        assertThat(msgs.size()).isGreaterThanOrEqualTo(5);

        String id1 = msgs.get(1).get("content").get(0).get("id").asText();
        String id2 = msgs.get(3).get("content").get(0).get("id").asText();
        assertThat(id1).isNotBlank();
        assertThat(id2).isNotBlank().isNotEqualTo(id1);

        assertThat(msgs.get(1).get("content").get(0).get("type").asText()).isEqualTo("tool_use");
        assertThat(msgs.get(1).get("content").get(0).get("name").asText()).isEqualTo("lookup");
        assertThat(msgs.get(2).get("content").get(0).get("type").asText()).isEqualTo("tool_result");
        assertThat(msgs.get(2).get("content").get(0).get("tool_use_id").asText())
                .isEqualTo(id1);

        assertThat(msgs.get(3).get("content").get(0).get("type").asText()).isEqualTo("tool_use");
        assertThat(msgs.get(3).get("content").get(0).get("name").asText()).isEqualTo(second);
        assertThat(msgs.get(4).get("content").get(0).get("type").asText()).isEqualTo("tool_result");
        assertThat(msgs.get(4).get("content").get(0).get("tool_use_id").asText())
                .isEqualTo(id2);
    }

    @Test
    void preservesFractionalPrecisionInStringifiedArguments() {
        ObjectNode input = JSON.createObjectNode().put("model", "claude-3");
        var messages = input.putArray("messages");
        messages.addObject().put("role", "user").put("content", "hi");
        ObjectNode assistant = messages.addObject().put("role", "assistant");
        assistant.putNull("content");
        assistant.set("function_call", legacyCall("lookup", "{\"q\":0.123456789012345678901}"));
        messages.addObject().put("role", "function").put("name", "lookup").put("content", "sunny");
        input.putArray("functions").addObject().put("name", "lookup");

        BigDecimal q = parse(input)
                .get("messages")
                .get(1)
                .get("content")
                .get(0)
                .get("input")
                .get("q")
                .decimalValue();
        assertThat(q).isEqualByComparingTo("0.123456789012345678901");
    }

    @Test
    void mapsNoHistoryChoiceToAnthropicToolChoice() {
        JsonNode auto = parse(noHistory(null)).get("tool_choice");
        assertThat(auto.get("type").asText()).isEqualTo("auto");
        assertThat(auto.get("disable_parallel_tool_use").asBoolean()).isTrue();

        JsonNode noneChoice = parse(noHistory(JSON.readTree("\"none\""))).get("tool_choice");
        assertThat(noneChoice.get("type").asText()).isEqualTo("none");
        assertThat(noneChoice.path("disable_parallel_tool_use").asBoolean()).isFalse();

        JsonNode named =
                parse(noHistory(JSON.createObjectNode().put("name", "lookup"))).get("tool_choice");
        assertThat(named.get("type").asText()).isEqualTo("tool");
        assertThat(named.get("name").asText()).isEqualTo("lookup");
        assertThat(named.get("disable_parallel_tool_use").asBoolean()).isTrue();
    }

    private static ObjectNode noHistory(JsonNode functionCall) {
        ObjectNode input = JSON.createObjectNode().put("model", "claude-3");
        input.putArray("messages").addObject().put("role", "user").put("content", "hi");
        input.putArray("functions").addObject().put("name", "lookup");
        if (functionCall != null) {
            input.set("function_call", functionCall);
        }
        return input;
    }

    @Test
    void roundTripsLegacyCallAndResultThroughBothValidators() {
        String resultText = "sunny \uD83C\uDF19 caf\u00e9";
        ObjectNode input = JSON.createObjectNode().put("model", "claude-3");
        var messages = input.putArray("messages");
        messages.addObject().put("role", "user").put("content", "hi");
        ObjectNode assistant = messages.addObject().put("role", "assistant");
        assistant.put("content", "checking");
        assistant.set("function_call", legacyCall("lookup", "{\"city\":\"\u4eac\u90fd\",\"days\":3}"));
        messages.addObject().put("role", "function").put("name", "lookup").put("content", resultText);
        ObjectNode parameters = input.putArray("functions")
                .addObject()
                .put("name", "lookup")
                .put("description", "Look up weather")
                .putObject("parameters")
                .put("type", "object");
        parameters.putArray("required").add("city");
        parameters.putObject("properties").putObject("city").put("type", "string");
        input.putObject("function_call").put("name", "lookup");

        ObjectNode nativeBody = parse(input);
        ObjectNode modern =
                OpenAiAnthropicBridge.request(AnthropicMessages.request(JSON.writeValueAsBytes(nativeBody)));

        assertThat(modern).isNotNull();
        JsonNode tool = modern.get("tools").get(0);
        assertThat(tool.get("type").asText()).isEqualTo("function");
        assertThat(tool.get("function").get("name").asText()).isEqualTo("lookup");
        assertThat(tool.get("function").get("description").asText()).isEqualTo("Look up weather");
        assertThat(tool.get("function").get("parameters")).isEqualTo(parameters);
        assertThat(modern.get("tool_choice").get("type").asText()).isEqualTo("function");
        assertThat(modern.get("tool_choice").get("function").get("name").asText())
                .isEqualTo("lookup");
        assertThat(modern.get("parallel_tool_calls").booleanValue()).isFalse();

        JsonNode msgs = modern.get("messages");
        assertThat(msgs.size()).isEqualTo(3);
        JsonNode call = msgs.get(1).get("tool_calls").get(0);
        String callId = call.get("id").asText();
        assertThat(callId).isNotBlank();
        assertThat(call.get("type").asText()).isEqualTo("function");
        assertThat(call.get("function").get("name").asText()).isEqualTo("lookup");
        assertThat(JSON.readTree(call.get("function").get("arguments").textValue()))
                .isEqualTo(JSON.readTree("{\"city\":\"\u4eac\u90fd\",\"days\":3}"));
        assertThat(msgs.get(2).get("role").asText()).isEqualTo("tool");
        assertThat(msgs.get(2).get("tool_call_id").asText()).isEqualTo(callId);
        assertThat(msgs.get(2).get("content").get(0).get("text").asText()).isEqualTo(resultText);
    }

    @Test
    void convertsBufferedNativeTextAndToolUse() {
        ObjectNode input = JSON.createObjectNode().put("model", "claude-3");
        input.putArray("messages").addObject().put("role", "user").put("content", "hi");
        input.putArray("functions").addObject().put("name", "lookup");
        var body = OpenAiChatJson.request(JSON.writeValueAsBytes(input));

        byte[] bytes =
                """
                {"type":"message","id":"m1","model":"claude","role":"assistant","content":[{"type":"text","text":"hello"},{"type":"tool_use","id":"id1","name":"lookup","input":{"q":0.123456789012345678901}}],"stop_reason":"tool_use","usage":{"input_tokens":1,"output_tokens":2}}
                """
                        .getBytes(StandardCharsets.UTF_8);

        ObjectNode resp =
                OpenAiChatJson.response(AnthropicChat.response(bytes, true), "m", OpenAiTools.selection(body));
        JsonNode message = resp.get("choices").get(0).get("message");
        assertThat(message.get("content").asText()).isEqualTo("hello");
        assertThat(message.get("function_call").get("name").asText()).isEqualTo("lookup");
        BigDecimal q = OpenAiChatJson.requestObject(message.get("function_call")
                        .get("arguments")
                        .textValue()
                        .getBytes(StandardCharsets.UTF_8))
                .get("q")
                .decimalValue();
        assertThat(q).isEqualByComparingTo("0.123456789012345678901");
    }
}
