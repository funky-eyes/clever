package icu.funkye.clever.plugins;

import icu.funkye.clever.plugins.builtin.OutputLengthGuardPlugin;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class OutputLengthGuardPluginTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private final OutputLengthGuardPlugin plugin = new OutputLengthGuardPlugin();

    @Test
    void truncatesMcpTextAndEmbeddedResourceText() throws Exception {
        JsonNode result = JSON.readTree(
                """
                {"content":[
                  {"type":"text","text":"abcdefghijklmnop"},
                  {"type":"resource","resource":{"uri":"file:///x","text":"qrstuvwxyz123456"}}
                ]}
                """);
        JsonNode config = JSON.readTree(
                """
                {"max_chars":10,"strategy":"truncate","ellipsis":"...","limit_mode":"character"}
                """);

        PluginDecision decision = plugin.onToolPostInvoke(context(result), config);

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.value().at("/content/0/text").asText()).isEqualTo("abcdefg...");
        assertThat(decision.value().at("/content/1/resource/text").asText()).isEqualTo("qrstuvw...");
    }

    @Test
    void structuredContentIsRecursivelyGuardedAndRegeneratesTextContent() throws Exception {
        JsonNode result = JSON.readTree(
                """
                {"structuredContent":{"nested":{"message":"this is far too long"}},
                 "content":[{"type":"text","text":"old"}]}
                """);
        JsonNode config = JSON.readTree(
                """
                {"max_chars":8,"strategy":"truncate","ellipsis":"…","max_recursion_depth":10,"max_structure_size":100}
                """);

        PluginDecision decision = plugin.onToolPostInvoke(context(result), config);

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.value().at("/structuredContent/nested/message").asText())
                .isEqualTo("this is…");
        assertThat(decision.value().at("/content/0/type").asText()).isEqualTo("text");
        assertThat(decision.value().at("/content/0/text").asText()).contains("this is…");
    }

    @Test
    void blockStrategyRejectsOversizedOutputButPreservesNumericStrings() throws Exception {
        JsonNode config = JSON.readTree("{\"max_chars\":5,\"strategy\":\"block\"}");
        PluginDecision blocked =
                plugin.onToolPostInvoke(context(JSON.getNodeFactory().textNode("abcdef")), config);
        PluginDecision numeric =
                plugin.onToolPostInvoke(context(JSON.getNodeFactory().textNode("123456789")), config);

        assertThat(blocked.allowed()).isFalse();
        assertThat(blocked.reason()).contains("out of bounds");
        assertThat(numeric.allowed()).isTrue();
        assertThat(numeric.value().asText()).isEqualTo("123456789");
    }

    @Test
    void validatesContextForgeBindingConfigBounds() throws Exception {
        assertThat(plugin.validateToolBindingConfig(JSON.readTree("{\"chars_per_token\":11}")))
                .singleElement()
                .asString()
                .contains("chars_per_token");
        assertThat(plugin.validateToolBindingConfig(JSON.readTree("{\"min_chars\":10,\"max_chars\":5}")))
                .singleElement()
                .asString()
                .contains("min_chars");
        assertThat(plugin.validateToolBindingConfig(JSON.readTree("{\"max_chars\":1000,\"strategy\":\"truncate\"}")))
                .isEmpty();
    }

    private static ToolPostInvokeContext context(JsonNode result) {
        return new ToolPostInvokeContext(
                "echo",
                JSON.createObjectNode(),
                result,
                "user-1",
                "session",
                Set.of("tools.execute"),
                Set.of("team-1"),
                "server-1",
                "model",
                "team-1");
    }
}
