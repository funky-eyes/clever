package icu.funkye.clever.mcpapps;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpAppsPermissionSchemaTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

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
