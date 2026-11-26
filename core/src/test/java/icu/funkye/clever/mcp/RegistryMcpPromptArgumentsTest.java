package icu.funkye.clever.mcp;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RegistryMcpPromptArgumentsTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void acceptsStringArgumentsAndAllowsUnknownStringExtensions() {
        ArrayNode definitions = JSON.createArrayNode();
        definitions.addObject().put("name", "query").put("required", true);
        definitions.addObject().put("name", "style");

        ObjectNode arguments = JSON.createObjectNode();
        arguments.put("query", "weather");
        arguments.put("extension", "value");

        assertThatCode(() -> RegistryMcpGatewayService.validatePromptInvocationArguments(
                        arguments, definitions, -32602, "invalid prompt"))
                .doesNotThrowAnyException();
    }

    @Test
    void missingRequiredArgumentIsAttributedToClientBeforePlugin() {
        ArrayNode definitions = JSON.createArrayNode();
        definitions.addObject().put("name", "query").put("required", true);

        assertThatThrownBy(() -> RegistryMcpGatewayService.validatePromptInvocationArguments(
                        JSON.createObjectNode(), definitions, -32602, "invalid prompt"))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32602))
                .hasMessageContaining("missing required argument query");
    }

    @Test
    void pluginCannotChangePromptArgumentIntoNonStringValue() {
        ArrayNode definitions = JSON.createArrayNode();
        definitions.addObject().put("name", "query");
        ObjectNode transformed = JSON.createObjectNode();
        transformed.putObject("query").put("nested", true);

        assertThatThrownBy(() -> RegistryMcpGatewayService.validatePromptInvocationArguments(
                        transformed, definitions, -32603, "plugin invalid"))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32603))
                .hasMessageContaining("argument query must be a string");
    }

    @Test
    void optionalAdvertisedArgumentMayBeAbsent() {
        ArrayNode definitions = JSON.createArrayNode();
        definitions.addObject().put("name", "query").put("required", false);

        assertThatCode(() -> RegistryMcpGatewayService.validatePromptInvocationArguments(
                        JSON.createObjectNode(), definitions, -32602, "invalid prompt"))
                .doesNotThrowAnyException();
    }
}
