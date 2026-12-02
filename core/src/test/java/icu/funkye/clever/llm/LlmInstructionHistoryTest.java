package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmInstructionHistoryTest {
    @Test
    void keepsInstructionsAfterTheAssistantInsteadOfHoistingThemToTheSystemPrefix() {
        var chat = request(
                """
                {"model":"alias","messages":[
                  {"role":"system","content":"opening instruction"},
                  {"role":"user","content":"first turn"},
                  {"role":"assistant","content":"assistant reply"},
                  {"role":"developer","content":"later instruction"},
                  {"role":"system","content":[{"type":"text","text":"second reminder"}]},
                  {"role":"user","content":"follow-up"}]}
                """);
        for (ObjectNode wire : List.of(AnthropicChat.request(chat, "provider"), BedrockConverse.request(chat))) {
            assertThat(wire.path("system").size()).isEqualTo(1);
            assertThat(wire.at("/system/0/text").asText()).isEqualTo("opening instruction");
            assertThat(wire.path("messages").size()).isEqualTo(3);
            assertThat(wire.at("/messages/2/role").asText()).isEqualTo("user");
            assertThat(wire.at("/messages/2/content/1/text").asText()).isEqualTo("later instruction");
            assertThat(wire.at("/messages/2/content/3/text").asText()).isEqualTo("second reminder");
            assertThat(wire.at("/messages/2/content/4/text").asText()).isEqualTo("follow-up");
        }
        var vertex = VertexGeminiWire.request(chat, true, false);
        assertThat(vertex.path("systemInstruction").path("parts").size()).isEqualTo(1);
        assertThat(vertex.at("/systemInstruction/parts/0/text").asText()).isEqualTo("opening instruction");
        assertThat(vertex.path("contents").size()).isEqualTo(3);
        assertThat(vertex.at("/contents/2/role").asText()).isEqualTo("user");
        assertThat(vertex.at("/contents/2/parts/1/text").asText()).isEqualTo("later instruction");
        assertThat(vertex.at("/contents/2/parts/3/text").asText()).isEqualTo("second reminder");
        assertThat(vertex.at("/contents/2/parts/4/text").asText()).isEqualTo("follow-up");
    }

    @Test
    void rejectsOutstandingDuplicateAndOutOfOrderToolResultsDespiteInterleavedInstructions() {
        String prefix =
                """
                {"model":"alias","messages":[
                  {"role":"user","content":"first turn"},
                  {"role":"assistant","tool_calls":[
                    {"id":"call_a","type":"function","function":{"name":"lookup","arguments":"{}"}},
                    {"id":"call_b","type":"function","function":{"name":"lookup","arguments":"{}"}}]},
                  {"role":"tool","tool_call_id":"call_a","content":"first result"},
                  {"role":"developer","content":"reminder"}
                """;
        List<Function<ObjectNode, ObjectNode>> adapters = List.of(
                chat -> AnthropicChat.request(chat, "provider"),
                BedrockConverse::request,
                chat -> VertexGeminiWire.request(chat, true, false));
        for (String suffix : List.of(
                "]}",
                ", {\"role\":\"tool\",\"tool_call_id\":\"call_a\",\"content\":\"duplicate\"}]}",
                ", {\"role\":\"user\",\"content\":\"interruption\"},"
                        + " {\"role\":\"tool\",\"tool_call_id\":\"call_b\",\"content\":\"late result\"}]}")) {
            var invalid = request(prefix + suffix);
            for (var adapter : adapters)
                assertThatThrownBy(() -> adapter.apply(invalid)).isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    private static ObjectNode request(String json) {
        return OpenAiChatJson.request(json.getBytes(StandardCharsets.UTF_8));
    }
}
