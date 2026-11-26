package icu.funkye.clever.mcpapps;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpAppsUiUriSyntaxTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final McpAppsPolicy POLICY = new McpAppsPolicy(true);

    @Test
    void toolLinkageRejectsUiSchemeFormsThatCannotMintAppBridgeSessions() {
        for (String uri : List.of("ui:/widget", "ui:widget", "ui:", "ui://")) {
            ObjectNode metadata = JSON.createObjectNode();
            metadata.putObject(McpAppsPolicy.EXTENSION_ID).put("resourceUri", uri);
            assertThatThrownBy(() -> POLICY.validateToolExtensionMetadata(metadata))
                    .as(uri)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("ui://");
        }
    }

    @Test
    void uiSchemeResourcesCannotBypassMcpAppsValidationWithSingleSlashForm() {
        for (String uri : List.of("ui:/widget", "ui:widget")) {
            assertThatThrownBy(() -> POLICY.validateUiResource(uri, "text/plain", null))
                    .as(uri)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("ui://");
        }
    }

    @Test
    void canonicalUiDoubleSlashFormsRemainValid() {
        for (String uri : List.of("ui://widget", "ui://widget/view.html", "UI://widget/view.html", "ui:///view.html")) {
            assertThatCode(() -> POLICY.validateUiResource(uri, McpAppsPolicy.RESOURCE_MIME_TYPE, null))
                    .as(uri)
                    .doesNotThrowAnyException();
        }
    }
}
