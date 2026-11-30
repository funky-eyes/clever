package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiChatContentTest {
    private static final String TEXT = """
            {"type":"text","text":"看图，서울"}
            """;

    @Test
    void preservesTypedTextForEachRoleAndAssistantToolTurns() {
        for (String role : List.of("developer", "system", "user", "assistant", "tool")) {
            ObjectNode parsed = request(message(role, "[" + TEXT + "]"));
            assertThat(parsed.at("/messages/0/content/0/text").textValue()).isEqualTo("看图，서울");
        }
        ObjectNode parsed = request(
                """
                {"role":"assistant","content":null,"tool_calls":[
                  {"id":"call_0","type":"function","function":{"name":"lookup","arguments":"{}"}}]}
                """);
        assertThat(parsed.at("/messages/0/tool_calls/0/id").textValue()).isEqualTo("call_0");
    }

    @Test
    void acceptsOrderedUserPartsAndPreservesImageReferences() {
        var url = "HTTPS://images.example.test/photo%20a.png?sig=a%2Fb";
        var data = "data:image/png;base64,AAAAAA==";
        var parsed = request(message("user", "[" + TEXT + "," + image(url) + "," + image(data) + "]"));
        assertThat(parsed.at("/messages/0/content/1/image_url/url").textValue()).isEqualTo(url);
        assertThat(parsed.at("/messages/0/content/2/image_url/url").textValue()).isEqualTo(data);
        assertThat(parsed.at("/messages/0/content/1/image_url/detail").textValue())
                .isEqualTo("high");
    }

    @Test
    void rejectsInvalidShapesAndRolesBeforeDispatch() {
        for (String content : List.of(
                "[]",
                "[null]",
                "[42]",
                "[{}]",
                "[{\"type\":{}}]",
                "[{\"type\":\"text\",\"text\":false}]",
                "[{\"type\":\"text\",\"text\":\"x\",\"image_url\":{}}]",
                "[{\"type\":\"input_audio\",\"input_audio\":{}}]",
                "[{\"type\":\"image_url\",\"image_url\":{\"url\":true}}]",
                "[" + image("https://example.test").replace("\"high\"", "\"medium\"") + "]",
                "[" + image("https://example.test").replace("\"high\"", "null") + "]")) {
            reject(message("user", content));
        }
        for (String role : List.of("developer", "system", "assistant", "tool")) {
            reject(message(role, "[" + image("https://example.test") + "]"));
        }
    }

    @Test
    void rejectsUnsupportedUrlAndInvalidBase64() {
        for (String url : List.of(
                "http://example.test/x",
                "file:///tmp/x.png",
                "//example.test/x",
                "https:///x",
                "https://u:p@example.test/x",
                "https://example.test/x#fragment",
                "https://example.test:65536/x",
                "https://example.test:0/x",
                "https://example.test/%zz",
                "data:image/svg+xml;base64,AAAA",
                "data:image/webp;base64,",
                "data:image/png;base64,AAA",
                "data:image/gif;base64,A===",
                "data:image/jpeg;base64,AA_A",
                "data:image/png;base64,AAAA AA=")) {
            reject(message("user", "[" + image(url) + "]"));
        }
        for (String mime : List.of("png", "webp", "jpeg", "gif")) {
            request(message("user", "[" + image("data:image/" + mime + ";base64,AQ==") + "]"));
        }
    }

    private static String message(String role, String content) {
        return "{\"role\":\"" + role + "\",\"content\":" + content
                + ("tool".equals(role) ? ",\"tool_call_id\":\"call_0\"" : "") + "}";
    }

    private static String image(String url) {
        return "{\"type\":\"image_url\",\"image_url\":{\"url\":\"" + url + "\",\"detail\":\"high\"}}";
    }

    private static ObjectNode request(String message) {
        return OpenAiChatJson.request(
                ("{\"model\":\"public\",\"messages\":[" + message + "]}").getBytes(StandardCharsets.UTF_8));
    }

    private static void reject(String message) {
        assertThatThrownBy(() -> request(message)).isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> {
            assertThat(failure.status).isEqualTo(400);
            assertThat(failure.param).isEqualTo("messages");
        });
    }
}
