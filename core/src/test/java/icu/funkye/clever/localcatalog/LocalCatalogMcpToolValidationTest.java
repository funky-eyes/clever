package icu.funkye.clever.localcatalog;

import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalCatalogMcpToolValidationTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void acceptsBoundedMcpToolSchemas() throws Exception {
        JsonNode input = JSON.readTree(
                """
                {"type":"object","required":["id"],"properties":{"id":{"type":"integer","minimum":1}}}
                """);
        JsonNode output = JSON.readTree(
                """
                {"type":"object","required":["ok"],"properties":{"ok":{"type":"boolean"}}}
                """);

        assertThatCode(() -> LocalCatalogManagementApi.validateMcpToolRecord(tool(input, output)))
                .doesNotThrowAnyException();
    }

    @Test
    void rejectsNonObjectInputRootBeforePersistence() {
        JsonNode input = JSON.createObjectNode().put("type", "array");

        assertThatThrownBy(() -> LocalCatalogManagementApi.validateMcpToolRecord(tool(input, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("root type=object");
    }

    @Test
    void rejectsUnsupportedOrExternalSchemasBeforePersistence() throws Exception {
        JsonNode unsupportedInput = JSON.readTree(
                """
                {"type":"object","patternProperties":{".*":{"type":"string"}}}
                """);
        JsonNode externalOutput = JSON.readTree(
                """
                {"type":"object","$ref":"https://schemas.example.test/out.json"}
                """);

        assertThatThrownBy(() -> LocalCatalogManagementApi.validateMcpToolRecord(tool(unsupportedInput, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("inputSchema")
                .hasMessageContaining("patternProperties");

        assertThatThrownBy(() -> LocalCatalogManagementApi.validateMcpToolRecord(
                        tool(JSON.createObjectNode().put("type", "object"), externalOutput)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("outputSchema")
                .hasMessageContaining("$ref");
    }

    @Test
    void rejectsNonAbsoluteLocalResourceUrisBeforePersistence() {
        LocalResourceRecord resource = new LocalResourceRecord(
                "resource-1",
                "relative/path",
                "resource",
                null,
                "text/plain",
                "body",
                null,
                JSON.createArrayNode(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L);

        assertThatThrownBy(() -> LocalCatalogManagementApi.validateMcpResourceRecord(resource))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Resource")
                .hasMessageContaining("uri");
    }

    @Test
    void rejectsMalformedPromptArgumentsBeforePersistence() {
        var arguments = JSON.createArrayNode();
        arguments.addObject().put("name", "id").put("required", "yes");
        LocalPromptRecord prompt = new LocalPromptRecord(
                "prompt-1",
                "prompt",
                null,
                null,
                "Hello {id}",
                arguments,
                JSON.createArrayNode(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L);

        assertThatThrownBy(() -> LocalCatalogManagementApi.validateMcpPromptRecord(prompt))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("required")
                .hasMessageContaining("boolean");
    }

    @Test
    void acceptsValidLocalResourceAndPromptDescriptors() {
        LocalResourceRecord resource = new LocalResourceRecord(
                "resource-1",
                "demo://resource/1",
                "resource",
                null,
                "text/plain",
                "body",
                null,
                JSON.createArrayNode(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L);
        var arguments = JSON.createArrayNode();
        arguments.addObject().put("name", "id").put("description", "Identifier").put("required", true);
        LocalPromptRecord prompt = new LocalPromptRecord(
                "prompt-1",
                "prompt",
                null,
                null,
                "Hello {id}",
                arguments,
                JSON.createArrayNode(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L);

        assertThatCode(() -> LocalCatalogManagementApi.validateMcpResourceRecord(resource))
                .doesNotThrowAnyException();
        assertThatCode(() -> LocalCatalogManagementApi.validateMcpPromptRecord(prompt))
                .doesNotThrowAnyException();
    }

    private static LocalToolRecord tool(JsonNode inputSchema, JsonNode outputSchema) {
        return new LocalToolRecord(
                "tool-1",
                "tool",
                null,
                "https://example.test/tool",
                "POST",
                null,
                null,
                inputSchema,
                outputSchema,
                null,
                null,
                JSON.createArrayNode(),
                null,
                null,
                null,
                5_000L,
                null,
                null,
                JSON.createObjectNode(),
                JSON.createObjectNode(),
                true,
                JSON.createArrayNode(),
                JSON.createArrayNode(),
                JSON.createArrayNode(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L);
    }
}
