package icu.funkye.clever.plugins;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ToolPreviewOutputBudgetTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void normalJsonAndUtf8ReturnExactValidEncoding() throws Exception {
        ObjectNode value = JSON.createObjectNode();
        value.put("message", "quotes \" and emoji \uD83D\uDE80");
        value.putArray("items").add(1).add(true).addNull();
        byte[] encoded = ToolPreviewOutputBudget.encodeResponse(value);
        assertThat(encoded.length).isLessThan(ToolPreviewOutputBudget.MAX_RESPONSE_BYTES);
        assertThat(JSON.readTree(encoded)).isEqualTo(value);
    }

    @Test
    void rejectsDeepWideAndCyclicPluginTreesBeforeSerialization() {
        ObjectNode deep = JSON.createObjectNode();
        ObjectNode current = deep;
        for (int i = 0; i < ToolPreviewOutputBudget.MAX_JSON_DEPTH + 2; i++) {
            current = current.putObject("next");
        }
        assertThatThrownBy(() -> ToolPreviewOutputBudget.check(deep))
                .isInstanceOf(ToolPreviewOutputBudget.Exceeded.class);

        ArrayNode wide = JSON.createArrayNode();
        for (int i = 0; i < ToolPreviewOutputBudget.MAX_JSON_NODES; i++) wide.add(i);
        assertThatThrownBy(() -> ToolPreviewOutputBudget.check(wide))
                .isInstanceOf(ToolPreviewOutputBudget.Exceeded.class);

        ObjectNode cyclic = JSON.createObjectNode();
        cyclic.set("self", cyclic);
        assertThatThrownBy(() -> ToolPreviewOutputBudget.check(cyclic))
                .isInstanceOf(ToolPreviewOutputBudget.Exceeded.class);
    }

    @Test
    void rejectsLargeStringBeforeCopyAndEscapedUtf8OverflowAtExactByteBoundary() {
        JsonNode huge = JSON.createObjectNode().put("data", "x".repeat(ToolPreviewOutputBudget.MAX_RESPONSE_BYTES + 1));
        assertThatThrownBy(() -> ToolPreviewOutputBudget.check(huge))
                .isInstanceOf(ToolPreviewOutputBudget.Exceeded.class);

        // Raw character count fits, but JSON-escaped quotes require twice
        // the number of UTF-8 bytes. The writer must enforce the real size.
        JsonNode escaped =
                JSON.createObjectNode().put("data", "\"".repeat(ToolPreviewOutputBudget.MAX_RESPONSE_BYTES / 2 + 128));
        ToolPreviewOutputBudget.check(escaped);
        assertThatThrownBy(() -> ToolPreviewOutputBudget.encodeResponse(escaped))
                .isInstanceOf(ToolPreviewOutputBudget.Exceeded.class);
    }

    @Test
    void doesNotChangeOrdinaryToolOrMcpJsonSerialization() throws Exception {
        ObjectNode value = JSON.createObjectNode().put("ok", true);
        assertThat(ToolPreviewOutputBudget.encodeResponse(value)).isEqualTo(JSON.writeValueAsBytes(value));
        assertThat(value.path("ok").asBoolean()).isTrue();
    }
}
