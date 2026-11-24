package icu.funkye.clever.tasks;

import icu.funkye.clever.mcp.McpServiceException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TaskCapabilityTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void declaredExtensionIsRecognized() throws Exception {
        JsonNode params = JSON.readTree(
                """
                {"_meta":{"io.modelcontextprotocol/clientCapabilities":{"extensions":{"io.modelcontextprotocol/tasks":{}}}}}
                """);
        assertThat(TaskCapability.declared(params)).isTrue();
        TaskCapability.require(params);
    }

    @Test
    void nonEmptyTasksCapabilityIsNotAValidDeclaration() throws Exception {
        JsonNode params = JSON.readTree(
                """
                {"_meta":{"io.modelcontextprotocol/clientCapabilities":{"extensions":{"io.modelcontextprotocol/tasks":{"unsupported":true}}}}}
                """);

        assertThat(TaskCapability.declared(params)).isFalse();
        assertThatThrownBy(() -> TaskCapability.require(params))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32021));
    }

    @Test
    void nullExtensionValueIsNotADeclaration() throws Exception {
        JsonNode params = JSON.readTree(
                """
                {"_meta":{"io.modelcontextprotocol/clientCapabilities":{"extensions":{"io.modelcontextprotocol/tasks":null}}}}
                """);

        assertThat(TaskCapability.declared(params)).isFalse();
    }

    @Test
    void missingCapabilityUsesFinalGaCodeAndRequiredCapabilitiesShape() throws Exception {
        JsonNode params = JSON.readTree(
                """
                {"_meta":{"io.modelcontextprotocol/clientCapabilities":{"extensions":{}}}}
                """);
        assertThatThrownBy(() -> TaskCapability.require(params))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error -> {
                    McpServiceException mcp = (McpServiceException) error;
                    assertThat(mcp.code()).isEqualTo(-32021);
                    assertThat(mcp.data()
                                    .path("requiredCapabilities")
                                    .path("extensions")
                                    .has("io.modelcontextprotocol/tasks"))
                            .isTrue();
                });
    }
}
