package icu.funkye.clever.mcpapps;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

class McpAppsPermissionSchemaTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void rejectsPermissionOptionsThatStableHostsDoNotInterpret() throws Exception {
        ObjectNode metadata = (ObjectNode) JSON.readTree("""
                {
                  "io.modelcontextprotocol/ui": {
                    "permissions": {
                      "camera": {"mode":"raw"}
                    }
                  }
                }
                """);

        assertThatThrownBy(() -> new McpAppsPolicy(true).validateUiResource(
                "ui://widgets/camera", McpAppsPolicy.RESOURCE_MIME_TYPE, metadata))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("empty objects");
    }
}
