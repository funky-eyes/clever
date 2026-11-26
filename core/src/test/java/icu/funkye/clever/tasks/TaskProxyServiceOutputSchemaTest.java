package icu.funkye.clever.tasks;

import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.lang.reflect.Proxy;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TaskProxyServiceOutputSchemaTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void completedToolTaskEnforcesSupportedOutputSchema() throws Exception {
        JsonNode outputSchema = JSON.readTree(
                """
                {"type":"object","required":["id"],"properties":{"id":{"type":"integer","minimum":1}}}
                """);
        ToolRecord tool = tool(outputSchema);
        TaskProxyService service = new TaskProxyService(registry(tool), null, null);
        TaskBinding binding = binding(0L);

        ObjectNode valid = completed(JSON.createObjectNode().put("id", 7), false);
        assertThatCode(() -> service.validateCompletedToolOutput(binding, valid))
                .doesNotThrowAnyException();

        ObjectNode invalid = completed(JSON.createObjectNode().put("id", 0), false);
        assertThatThrownBy(() -> service.validateCompletedToolOutput(binding, invalid))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32603))
                .hasMessageContaining("outputSchema")
                .hasMessageContaining("minimum");
    }

    @Test
    void refreshedToolSchemaDoesNotRetroactivelyInvalidateOlderTaskContract() throws Exception {
        JsonNode currentSchema = JSON.readTree(
                """
                {"type":"object","required":["newField"],"properties":{"newField":{"type":"string"}}}
                """);
        ToolRecord refreshed = new ToolRecord(
                "tool-1",
                "g1",
                "tool",
                null,
                JSON.createObjectNode().put("type", "object"),
                currentSchema,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                2L,
                2L);
        TaskProxyService service = new TaskProxyService(registry(refreshed), null, null);
        ObjectNode oldTaskResult = completed(JSON.createObjectNode().put("id", 7), false);

        assertThatCode(() -> service.validateCompletedToolOutput(binding(1L), oldTaskResult))
                .doesNotThrowAnyException();

        assertThatThrownBy(() -> service.validateCompletedToolOutput(binding(2L), oldTaskResult))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("outputSchema");
    }

    @Test
    void completedToolTaskRequiresStructuredContentForSupportedSchema() {
        ToolRecord tool = tool(JSON.createObjectNode().put("type", "object"));
        TaskProxyService service = new TaskProxyService(registry(tool), null, null);
        ObjectNode task = JSON.createObjectNode().put("status", "completed");
        ObjectNode result = task.putObject("result");
        result.putArray("content");

        assertThatThrownBy(() -> service.validateCompletedToolOutput(binding(), task))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("structuredContent");
    }

    @Test
    void toolLevelErrorIsStillACompletedTaskEvenWhenOutputSchemaWouldNotMatch() {
        ObjectNode outputSchema = JSON.createObjectNode().put("type", "object");
        outputSchema.putArray("required").add("id");
        ToolRecord tool = tool(outputSchema);
        TaskProxyService service = new TaskProxyService(registry(tool), null, null);
        ObjectNode task = completed(JSON.createObjectNode().put("error", "bad input"), true);

        assertThatCode(() -> service.validateCompletedToolOutput(binding(), task))
                .doesNotThrowAnyException();
    }

    @Test
    void unsupportedButProtocolValidOutputSchemaDoesNotBreakUntouchedUpstreamTask() throws Exception {
        JsonNode outputSchema = JSON.readTree(
                """
                {"type":"object","patternProperties":{"^x-":{"type":"string"}}}
                """);
        ToolRecord tool = tool(outputSchema);
        TaskProxyService service = new TaskProxyService(registry(tool), null, null);
        ObjectNode task = completed(JSON.createObjectNode().put("x-name", "value"), false);

        assertThatCode(() -> service.validateCompletedToolOutput(binding(), task))
                .doesNotThrowAnyException();
    }

    private static ObjectNode completed(JsonNode structured, boolean isError) {
        ObjectNode task = JSON.createObjectNode().put("status", "completed");
        ObjectNode result = task.putObject("result");
        result.putArray("content");
        result.set("structuredContent", structured.deepCopy());
        result.put("isError", isError);
        return task;
    }

    private static RegistryStore registry(ToolRecord tool) {
        return (RegistryStore) Proxy.newProxyInstance(
                RegistryStore.class.getClassLoader(), new Class<?>[] {RegistryStore.class}, (proxy, method, args) -> {
                    if ("getTool".equals(method.getName())) {
                        return tool.id().equals(args[0]) ? Optional.of(tool) : Optional.empty();
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private static ToolRecord tool(JsonNode outputSchema) {
        return new ToolRecord(
                "tool-1",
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

    private static TaskBinding binding() {
        return binding(0L);
    }

    private static TaskBinding binding(Long sourceVersion) {
        return new TaskBinding(
                "task-1",
                TaskBinding.PROVIDER_MCP_GATEWAY,
                "g1",
                "upstream-1",
                "alice",
                null,
                "tools/call",
                "tool",
                "tool-1",
                sourceVersion,
                "tools.execute",
                Visibility.PUBLIC,
                null,
                null,
                null,
                1L,
                null,
                1L,
                null,
                null,
                null,
                null,
                null);
    }
}
