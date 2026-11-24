package icu.funkye.clever.mcp;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Aggregate Direct Proxy discovery budget must account for actual JSON output. */
class DirectProxyCatalogBudgetTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void countsEscapedUtf8BytesAndArraySeparatorsAcrossPages() throws Exception {
        ObjectNode tool = JSON.createObjectNode().put("name", "echo");
        tool.set("inputSchema", JSON.createObjectNode().put("type", "object"));
        tool.put("description", "CJK界, emoji🙂, escaped\\nline");
        int serialized = JSON.writeValueAsBytes(tool).length;

        // The exact one-element JSON array budget includes '[' and ']'.
        DirectProxyCatalogBudget exact = new DirectProxyCatalogBudget(serialized + 2, 100, 8);
        exact.include(tool);
        assertThatThrownBy(() -> exact.include(tool))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("size limit")
                .satisfies(e -> assertThat(((McpServiceException) e).code()).isEqualTo(-32001));

        // Each additional item consumes one more byte for its separating comma.
        DirectProxyCatalogBudget enough = new DirectProxyCatalogBudget((serialized * 2) + 3, 100, 8);
        enough.include(tool);
        enough.include(tool);
        assertThatThrownBy(() -> enough.include(tool))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("size limit");
    }

    @Test
    void complexityAndDepthAreBoundedWithoutRecursion() throws Exception {
        ObjectNode deep = JSON.createObjectNode();
        ObjectNode cursor = deep;
        for (int i = 0; i < 8; i++) {
            cursor = cursor.putObject("nested");
        }
        DirectProxyCatalogBudget shallow = new DirectProxyCatalogBudget(4096, 100, 5);
        assertThatThrownBy(() -> shallow.include(deep))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("complexity limit");

        ObjectNode wide = JSON.createObjectNode();
        ArrayNode nodes = wide.putArray("items");
        for (int i = 0; i < 10; i++) nodes.add(i);
        DirectProxyCatalogBudget limitedNodes = new DirectProxyCatalogBudget(4096, 5, 20);
        assertThatThrownBy(() -> limitedNodes.include(wide))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("complexity limit");
    }

    @Test
    void cursorLimitsApplyToUtf8BytesNotJustCharacters() throws Exception {
        assertThat(DirectProxyCatalogBudget.cursor(
                        JSON.getNodeFactory().textNode("c".repeat(DirectProxyCatalogBudget.MAX_CURSOR_BYTES))))
                .hasSize(DirectProxyCatalogBudget.MAX_CURSOR_BYTES);
        assertThatThrownBy(() -> DirectProxyCatalogBudget.cursor(
                        JSON.getNodeFactory().textNode("c".repeat(DirectProxyCatalogBudget.MAX_CURSOR_BYTES + 1))))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Invalid direct-proxy Tool cursor");
        assertThatThrownBy(() ->
                        DirectProxyCatalogBudget.cursor(JSON.getNodeFactory().textNode("界".repeat(683))))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Invalid direct-proxy Tool cursor");
        assertThatThrownBy(() ->
                        DirectProxyCatalogBudget.cursor(JSON.getNodeFactory().nullNode()))
                .isInstanceOf(McpServiceException.class);
    }
}
