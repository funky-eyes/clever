package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class LlmUsageEstimatorTest {
    private static final ObjectNode PROMPT =
            json("""
            {"messages":[{"role":"user","content":"Hello"}]}
            """);

    @Test
    void accountsForModelProfileAndFragmentedToolOutput() {
        var gpt = LlmUsageEstimator.chat(PROMPT, "gpt-4o", false);
        var azure = LlmUsageEstimator.chat(PROMPT, "private-deployment", true);
        var compatible = LlmUsageEstimator.chat(PROMPT, "vendor/model", false);
        var complete = toolFragment("foo", "{\"a\":1}");
        var name = toolFragment("foo", "{");
        var fragment = toolFragment(null, "\"a\":1}");
        gpt.observe(complete);
        azure.observe(name);
        azure.observe(fragment);
        compatible.observe(complete);
        assertThat(gpt.counts()).isEqualTo(new LlmUsageStore.Counts(12, 4, null, 16, null, true));
        assertThat(azure.counts()).isEqualTo(gpt.counts());
        assertThat(compatible.counts()).isEqualTo(new LlmUsageStore.Counts(14, 5, null, 19, null, true));
    }

    @Test
    void leavesMediaAndWorkThatExceedsItsBoundUnknown() {
        assertThat(LlmUsageEstimator.chat(
                        json(
                                """
                {"messages":[{"role":"user","content":[{"type":"input_audio"}]}]}
                """),
                        "gpt-4o",
                        false))
                .isNull();
        var large = PROMPT.deepCopy();
        ((ObjectNode) large.path("messages").get(0)).put("content", "a".repeat(65_536));
        assertThat(LlmUsageEstimator.chat(large, "gpt-4o", false)).isNull();
        var estimate = LlmUsageEstimator.chat(PROMPT, "gpt-4o", false);
        estimate.observe(json("{\"role\":\"assistant\"}"));
        assertThat(estimate.counts()).isNull();
        estimate.observe(OpenAiChatJson.JSON.createObjectNode().put("content", "界".repeat(65_536)));
        assertThat(estimate.counts()).isNull();
        var fragmented = LlmUsageEstimator.chat(PROMPT, "gpt-4o", false);
        var small = json("{\"content\":\"a\"}");
        for (int i = 0; i < 4_097; i++) fragmented.observe(small);
        assertThat(fragmented.counts()).isNull();
    }

    private static ObjectNode toolFragment(String name, String arguments) {
        var root = OpenAiChatJson.JSON.createObjectNode();
        var function = root.putArray("tool_calls").addObject().putObject("function");
        if (name != null) function.put("name", name);
        function.put("arguments", arguments);
        return root;
    }

    private static ObjectNode json(String value) {
        return OpenAiChatJson.object(value.getBytes(StandardCharsets.UTF_8));
    }
}
