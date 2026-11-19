package icu.funkye.clever.mcpapps;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpAppsPermissionSchemaTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void rejectsPermissionOptionsThatStableHostsDoNotInterpret() throws Exception {
        ObjectNode metadata = (ObjectNode)
                JSON.readTree(
                        """
                {
                  "io.modelcontextprotocol/ui": {
                    "permissions": {
                      "camera": {"mode":"raw"}
                    }
                  }
                }
                """);

        assertThatThrownBy(() -> new McpAppsPolicy(true)
                        .validateUiResource("ui://widgets/camera", McpAppsPolicy.RESOURCE_MIME_TYPE, metadata))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("empty objects");
    }
}
