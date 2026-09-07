package icu.funkye.clever.mcpapps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.junit.jupiter.api.Test;

class McpAppsPolicyTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void capabilityIsDenyByDefaultAndUsesAnExplicitBridgeAllowlist() {
        assertThat(new McpAppsPolicy(false).capability()).isEmpty();
        ObjectNode capability = new McpAppsPolicy(true).capability();
        assertThat(capability.path("version").asText()).isEqualTo("2026-01-26");
        assertThat(capability.at("/resources/schemes").toString()).contains("ui://");
        assertThat(capability.at("/bridge/methods").toString())
                .contains("tools/call", "resources/read", "notifications/message", "ping")
                .doesNotContain("tools/list", "prompts/list");
    }

    @Test
    void validatesToolAudienceAndSplitsModelFromAppVisibility() throws Exception {
        ObjectNode metadata = (ObjectNode) JSON.readTree("""
                {"io.modelcontextprotocol/ui":{"audience":["app"],"resourceUri":"ui://widgets/search"}}
                """);
        McpAppsPolicy policy = new McpAppsPolicy(true);
        policy.validateToolExtensionMetadata(metadata);
        assertThat(policy.modelVisible(metadata)).isFalse();
        assertThat(policy.appVisible(metadata)).isTrue();

        ObjectNode both = (ObjectNode) JSON.readTree("""
                {"io.modelcontextprotocol/ui":{"audience":["model","app"]}}
                """);
        assertThat(policy.modelVisible(both)).isTrue();
        assertThat(policy.appVisible(both)).isTrue();
    }

    @Test
    void uiResourcesRequireFeatureFlagHtmlProfileCspAndSandbox() throws Exception {
        ObjectNode metadata = validResourceMetadata();
        assertThatThrownBy(() -> new McpAppsPolicy(false).validateUiResource(
                "ui://widgets/search", "text/html;profile=mcp-app", metadata))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("disabled");

        McpAppsPolicy policy = new McpAppsPolicy(true);
        policy.validateUiResource("ui://widgets/search", "text/html;charset=utf-8;profile=mcp-app", metadata);
        assertThatThrownBy(() -> policy.validateUiResource("ui://widgets/search", "text/html", metadata))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("profile=mcp-app");
    }

    @Test
    void rejectsDangerousCspAndSandboxCapabilities() throws Exception {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        ObjectNode unsafeCsp = validResourceMetadata();
        unsafeCsp.withObject(McpAppsPolicy.EXTENSION_ID).withObject("csp")
                .putArray("connectDomains").add("*");
        assertThatThrownBy(() -> policy.validateUiResource(
                "ui://widgets/search", "text/html;profile=mcp-app", unsafeCsp))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("forbidden");

        ObjectNode unsafeSandbox = validResourceMetadata();
        unsafeSandbox.withObject(McpAppsPolicy.EXTENSION_ID).putArray("sandbox").add("allow-same-origin");
        assertThatThrownBy(() -> policy.validateUiResource(
                "ui://widgets/search", "text/html;profile=mcp-app", unsafeSandbox))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("sandbox token");
    }

    @Test
    void rejectsCspSourceInjectionDelimitersBeforeHostRendering() throws Exception {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        for (String source : List.of(
                "https://api.example.test/;script-src",
                "https://api.example.test/'unsafe-eval'",
                "https://api.example.test/\"unsafe-inline\"",
                "https://api.example.test/a b")) {
            ObjectNode metadata = validResourceMetadata();
            metadata.withObject(McpAppsPolicy.EXTENSION_ID).withObject("csp")
                    .putArray("connectDomains").add(source);
            assertThatThrownBy(() -> policy.validateUiResource(
                    "ui://widgets/search", "text/html;profile=mcp-app", metadata))
                    .as(source)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("forbidden MCP Apps CSP source");
        }

        ObjectNode safe = validResourceMetadata();
        safe.withObject(McpAppsPolicy.EXTENSION_ID).withObject("csp")
                .putArray("connectDomains").add("https://api.example.test:8443");
        policy.validateUiResource("ui://widgets/search", "text/html;profile=mcp-app", safe);
    }

    @Test
    void acceptsSpecWebSocketAndResourceWildcardOrigins() throws Exception {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        ObjectNode metadata = validResourceMetadata();
        ObjectNode csp = metadata.withObject(McpAppsPolicy.EXTENSION_ID).withObject("csp");
        csp.putArray("connectDomains")
                .add("https://api.example.test")
                .add("wss://realtime.example.test")
                .add("ws://localhost:3000");
        csp.putArray("resourceDomains")
                .add("https://cdn.example.test/")
                .add("https://*.assets.example.test");
        policy.validateUiResource("ui://widgets/search", "text/html;profile=mcp-app", metadata);
    }

    @Test
    void rejectsCspSourcesThatAreNotFieldAppropriateOrigins() throws Exception {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        assertInvalidCspSource(policy, "connectDomains", "https://api.example.test/v1");
        assertInvalidCspSource(policy, "connectDomains", "https://api.example.test?tenant=a");
        assertInvalidCspSource(policy, "connectDomains", "https://api.example.test#fragment");
        assertInvalidCspSource(policy, "connectDomains", "https://*.example.test");
        assertInvalidCspSource(policy, "frameDomains", "wss://frames.example.test");
        assertInvalidCspSource(policy, "resourceDomains", "ws://assets.example.test");
        assertInvalidCspSource(policy, "resourceDomains", "https://*.127.0.0.1");
        assertInvalidCspSource(policy, "resourceDomains", "https://*.*.example.test");
    }

    @Test
    void validatesPermissionTokensAndResourceUri() throws Exception {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        ObjectNode metadata = validResourceMetadata();
        metadata.withObject(McpAppsPolicy.EXTENSION_ID).putArray("permissions")
                .add("clipboard-read").add("camera2");
        policy.validateUiResource("ui://widgets/search", "text/html;profile=mcp-app", metadata);

        metadata.withObject(McpAppsPolicy.EXTENSION_ID).putArray("permissions").add("Clipboard_Read");
        assertThatThrownBy(() -> policy.validateUiResource(
                "ui://widgets/search", "text/html;profile=mcp-app", metadata))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("permission");

        ObjectNode tool = (ObjectNode) JSON.readTree("""
                {"io.modelcontextprotocol/ui":{"audience":["app"],"resourceUri":"https://example.test/widget"}}
                """);
        assertThatThrownBy(() -> policy.validateToolExtensionMetadata(tool))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("ui://");
    }

    private static void assertInvalidCspSource(McpAppsPolicy policy, String key, String source) throws Exception {
        ObjectNode metadata = validResourceMetadata();
        metadata.withObject(McpAppsPolicy.EXTENSION_ID).withObject("csp")
                .putArray(key).add(source);
        assertThatThrownBy(() -> policy.validateUiResource(
                "ui://widgets/search", "text/html;profile=mcp-app", metadata))
                .as(key + "=" + source)
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static ObjectNode validResourceMetadata() throws Exception {
        return (ObjectNode) JSON.readTree("""
                {
                  "io.modelcontextprotocol/ui": {
                    "csp": {
                      "connectDomains": ["https://api.example.test"],
                      "resourceDomains": ["https://cdn.example.test"],
                      "frameDomains": [],
                      "baseUriDomains": []
                    },
                    "sandbox": ["allow-scripts", "allow-forms"],
                    "permissions": []
                  }
                }
                """);
    }
}
