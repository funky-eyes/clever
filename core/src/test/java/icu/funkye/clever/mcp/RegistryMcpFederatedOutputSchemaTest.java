package icu.funkye.clever.mcp;

import icu.funkye.clever.localcatalog.LocalToolRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RegistryMcpFederatedOutputSchemaTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void validatesSupportedFederatedOutputSchema() throws Exception {
        JsonNode schema = JSON.readTree(
                """
                {"type":"object","required":["id"],"properties":{"id":{"type":"integer","minimum":1}}}
                """);
        ToolRecord tool = tool(schema);
        ObjectNode valid = complete(JSON.createObjectNode().put("id", 7));

        assertThatCode(() -> RegistryMcpGatewayService.validateFederatedToolOutput(tool, valid, valid.deepCopy()))
                .doesNotThrowAnyException();

        ObjectNode invalid = complete(JSON.createObjectNode().put("id", 0));
        assertThatThrownBy(() -> RegistryMcpGatewayService.validateFederatedToolOutput(tool, invalid, invalid))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32603))
                .hasMessageContaining("outputSchema")
                .hasMessageContaining("minimum");
    }

    @Test
    void unsupportedSchemaMayPassThroughUntouchedButCannotBePluginRewritten() throws Exception {
        JsonNode schema = JSON.readTree(
                """
                {"type":"object","patternProperties":{"^x-":{"type":"string"}}}
                """);
        ToolRecord tool = tool(schema);
        ObjectNode upstream = complete(JSON.createObjectNode().put("x-name", "before"));

        assertThatCode(() -> RegistryMcpGatewayService.validateFederatedToolOutput(tool, upstream, upstream.deepCopy()))
                .doesNotThrowAnyException();

        ObjectNode rewritten = upstream.deepCopy();
        ((ObjectNode) rewritten.get("structuredContent")).put("x-name", "after");
        assertThatThrownBy(() -> RegistryMcpGatewayService.validateFederatedToolOutput(tool, upstream, rewritten))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Plugin transformed")
                .hasMessageContaining("outputSchema");
    }

    @Test
    void localToolExecutionErrorSkipsSuccessOutputSchemaValidation() throws Exception {
        JsonNode outputSchema = JSON.readTree(
                """
                {"type":"object","required":["id"],"properties":{"id":{"type":"integer"}}}
                """);
        LocalToolRecord tool = new LocalToolRecord(
                "local-1",
                "local",
                null,
                "https://example.test",
                "POST",
                null,
                JSON.createObjectNode(),
                JSON.createObjectNode().put("type", "object"),
                outputSchema,
                null,
                null,
                JSON.createArrayNode(),
                "none",
                null,
                null,
                1_000L,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L);
        ObjectNode error = JSON.createObjectNode();
        error.put("resultType", "complete");
        error.putArray("content").addObject().put("type", "text").put("text", "business error");
        error.put("isError", true);

        assertThatCode(() -> RegistryMcpGatewayService.validateLocalToolOutput(tool, error))
                .doesNotThrowAnyException();
    }

    @Test
    void successfulFederatedResultWithOutputSchemaRequiresStructuredContent() {
        ToolRecord tool = tool(JSON.createObjectNode().put("type", "object"));
        ObjectNode result = JSON.createObjectNode();
        result.put("resultType", "complete");
        result.putArray("content");

        assertThatThrownBy(() -> RegistryMcpGatewayService.validateFederatedToolOutput(tool, result, result))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("structuredContent");
    }

    private static ObjectNode complete(JsonNode structured) {
        ObjectNode result = JSON.createObjectNode();
        result.put("resultType", "complete");
        result.putArray("content");
        result.set("structuredContent", structured.deepCopy());
        return result;
    }

    private static ToolRecord tool(JsonNode outputSchema) {
        return new ToolRecord(
                "t1",
                "g1",
                "tool",
                null,
                JSON.createObjectNode().put("type", "object"),
                outputSchema,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L);
    }
}
