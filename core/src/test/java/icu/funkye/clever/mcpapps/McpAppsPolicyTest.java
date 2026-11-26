package icu.funkye.clever.mcpapps;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpAppsPolicyTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void capabilityUsesStableMimeTypeShapeAndIsDenyByDefault() {
        assertThat(new McpAppsPolicy(false).capability()).isEmpty();
        ObjectNode capability = new McpAppsPolicy(true).capability();
        assertThat(capability.path("mimeTypes").isArray()).isTrue();
        assertThat(capability.path("mimeTypes").toString()).contains(McpAppsPolicy.RESOURCE_MIME_TYPE);
        assertThat(capability.has("version")).isFalse();
        assertThat(capability.has("resources")).isFalse();
        assertThat(capability.has("bridge")).isFalse();
    }

    @Test
    void standardVisibilitySplitsModelFromAppAccess() throws Exception {
        ObjectNode metadata = (ObjectNode)
                JSON.readTree(
                        """
                {"io.modelcontextprotocol/ui":{"visibility":["app"],"resourceUri":"ui://widgets/search"}}
                """);
        McpAppsPolicy policy = new McpAppsPolicy(true);
        policy.validateToolExtensionMetadata(metadata);
        assertThat(policy.modelVisible(metadata)).isFalse();
        assertThat(policy.appVisible(metadata)).isTrue();

        ObjectNode both = (ObjectNode) JSON.readTree(
                """
                {"io.modelcontextprotocol/ui":{"visibility":["model","app"]}}
                """);
        assertThat(policy.modelVisible(both)).isTrue();
        assertThat(policy.appVisible(both)).isTrue();
    }

    @Test
    void toolMetadataRejectsResourceSecurityFields() throws Exception {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        for (String misplaced : List.of(
                "{\"io.modelcontextprotocol/ui\":{\"resourceUri\":\"ui://widgets/search\",\"csp\":{}}}",
                "{\"io.modelcontextprotocol/ui\":{\"resourceUri\":\"ui://widgets/search\",\"permissions\":{\"camera\":{}}}}")) {
            ObjectNode metadata = (ObjectNode) JSON.readTree(misplaced);
            assertThatThrownBy(() -> policy.validateToolExtensionMetadata(metadata))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("resource metadata");
        }
    }

    @Test
    void visibilityDefaultsToModelAndAppWhenOmitted() throws Exception {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        ObjectNode metadata = (ObjectNode)
                JSON.readTree(
                        """
                {"io.modelcontextprotocol/ui":{"resourceUri":"ui://widgets/search"}}
                """);
        policy.validateToolExtensionMetadata(metadata);
        assertThat(policy.modelVisible(metadata)).isTrue();
        assertThat(policy.appVisible(metadata)).isTrue();
    }

    @Test
    void legacyAudienceRemainsCompatibleAndMatchingDualFieldsAreAccepted() throws Exception {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        ObjectNode legacy = (ObjectNode)
                JSON.readTree(
                        """
                {"io.modelcontextprotocol/ui":{"audience":["app"],"resourceUri":"ui://widgets/search"}}
                """);
        policy.validateToolExtensionMetadata(legacy);
        assertThat(policy.modelVisible(legacy)).isFalse();
        assertThat(policy.appVisible(legacy)).isTrue();

        ObjectNode matching = (ObjectNode)
                JSON.readTree(
                        """
                {"io.modelcontextprotocol/ui":{"visibility":["app","model"],"audience":["model","app"]}}
                """);
        policy.validateToolExtensionMetadata(matching);
        assertThat(policy.modelVisible(matching)).isTrue();
        assertThat(policy.appVisible(matching)).isTrue();
    }

    @Test
    void conflictingOrMalformedVisibilityFailsClosed() throws Exception {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        ObjectNode conflict = (ObjectNode)
                JSON.readTree(
                        """
                {"io.modelcontextprotocol/ui":{"visibility":["model"],"audience":["app"]}}
                """);
        assertThatThrownBy(() -> policy.validateToolExtensionMetadata(conflict))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("conflicts");
        assertThat(policy.modelVisible(conflict)).isFalse();
        assertThat(policy.appVisible(conflict)).isFalse();

        for (String metadataJson : List.of(
                "{\"io.modelcontextprotocol/ui\":{\"visibility\":[]}}",
                "{\"io.modelcontextprotocol/ui\":{\"visibility\":[\"worker\"]}}",
                "{\"io.modelcontextprotocol/ui\":{\"visibility\":null}}")) {
            ObjectNode malformed = (ObjectNode) JSON.readTree(metadataJson);
            assertThatThrownBy(() -> policy.validateToolExtensionMetadata(malformed))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(policy.modelVisible(malformed)).isFalse();
            assertThat(policy.appVisible(malformed)).isFalse();
        }
    }

    @Test
    void uiResourcesRequireFeatureFlagAndHtmlProfileButAllowMissingMetadata() throws Exception {
        ObjectNode metadata = validResourceMetadata();
        assertThatThrownBy(() -> new McpAppsPolicy(false)
                        .validateUiResource("ui://widgets/search", "text/html;profile=mcp-app", metadata))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("disabled");

        McpAppsPolicy policy = new McpAppsPolicy(true);
        policy.validateUiResource("ui://widgets/search", "text/html;charset=utf-8;profile=mcp-app", metadata);
        policy.validateUiResource("ui://widgets/minimal", "text/html;profile=mcp-app", null);
        policy.validateUiResource("ui://widgets/empty-csp", "text/html;profile=mcp-app", (ObjectNode)
                JSON.readTree("{\"io.modelcontextprotocol/ui\":{\"csp\":{}}}"));
        assertThatThrownBy(() -> policy.validateUiResource("ui://widgets/search", "text/html", metadata))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("profile=mcp-app");
    }

    @Test
    void rejectsDangerousCspAndMalformedPermissions() throws Exception {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        ObjectNode unsafeCsp = validResourceMetadata();
        unsafeCsp
                .withObject(McpAppsPolicy.EXTENSION_ID)
                .withObject("csp")
                .putArray("connectDomains")
                .add("*");
        assertThatThrownBy(
                        () -> policy.validateUiResource("ui://widgets/search", "text/html;profile=mcp-app", unsafeCsp))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("forbidden");

        ObjectNode legacyArray = validResourceMetadata();
        legacyArray
                .withObject(McpAppsPolicy.EXTENSION_ID)
                .putArray("permissions")
                .add("camera");
        assertThatThrownBy(() ->
                        policy.validateUiResource("ui://widgets/search", "text/html;profile=mcp-app", legacyArray))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("permissions must be an object");

        ObjectNode unknownPermission = validResourceMetadata();
        unknownPermission
                .withObject(McpAppsPolicy.EXTENSION_ID)
                .putObject("permissions")
                .putObject("screenCapture");
        assertThatThrownBy(() -> policy.validateUiResource(
                        "ui://widgets/search", "text/html;profile=mcp-app", unknownPermission))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unsupported MCP Apps permission");

        ObjectNode scalarPermission = validResourceMetadata();
        scalarPermission
                .withObject(McpAppsPolicy.EXTENSION_ID)
                .putObject("permissions")
                .put("camera", true);
        assertThatThrownBy(() ->
                        policy.validateUiResource("ui://widgets/search", "text/html;profile=mcp-app", scalarPermission))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("permission values must be objects");
    }

    @Test
    void acceptsStablePermissionObjectsAndRenderingHints() throws Exception {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        ObjectNode metadata = (ObjectNode)
                JSON.readTree(
                        """
                {
                  "io.modelcontextprotocol/ui": {
                    "permissions": {
                      "camera": {},
                      "microphone": {},
                      "geolocation": {},
                      "clipboardWrite": {}
                    },
                    "domain": "app-content.example.test",
                    "prefersBorder": true
                  }
                }
                """);
        policy.validateUiResource("ui://widgets/search", "text/html;profile=mcp-app", metadata);

        ObjectNode badDomain = (ObjectNode) metadata.deepCopy();
        badDomain.withObject(McpAppsPolicy.EXTENSION_ID).put("domain", 42);
        assertThatThrownBy(
                        () -> policy.validateUiResource("ui://widgets/search", "text/html;profile=mcp-app", badDomain))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("domain");

        ObjectNode badBorder = (ObjectNode) metadata.deepCopy();
        badBorder.withObject(McpAppsPolicy.EXTENSION_ID).put("prefersBorder", "yes");
        assertThatThrownBy(
                        () -> policy.validateUiResource("ui://widgets/search", "text/html;profile=mcp-app", badBorder))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("prefersBorder");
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
            metadata.withObject(McpAppsPolicy.EXTENSION_ID)
                    .withObject("csp")
                    .putArray("connectDomains")
                    .add(source);
            assertThatThrownBy(() ->
                            policy.validateUiResource("ui://widgets/search", "text/html;profile=mcp-app", metadata))
                    .as(source)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("forbidden MCP Apps CSP source");
        }

        ObjectNode safe = validResourceMetadata();
        safe.withObject(McpAppsPolicy.EXTENSION_ID)
                .withObject("csp")
                .putArray("connectDomains")
                .add("https://api.example.test:8443");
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
        csp.putArray("resourceDomains").add("https://cdn.example.test/").add("https://*.assets.example.test");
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
    void validatesPermissionObjectsAndResourceUri() throws Exception {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        ObjectNode metadata = validResourceMetadata();
        metadata.withObject(McpAppsPolicy.EXTENSION_ID).putObject("permissions").putObject("clipboardWrite");
        policy.validateUiResource("ui://widgets/search", "text/html;profile=mcp-app", metadata);

        ObjectNode tool = (ObjectNode)
                JSON.readTree(
                        """
                {"io.modelcontextprotocol/ui":{"visibility":["app"],"resourceUri":"https://example.test/widget"}}
                """);
        assertThatThrownBy(() -> policy.validateToolExtensionMetadata(tool))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ui://");
    }

    private static void assertInvalidCspSource(McpAppsPolicy policy, String key, String source) throws Exception {
        ObjectNode metadata = validResourceMetadata();
        metadata.withObject(McpAppsPolicy.EXTENSION_ID)
                .withObject("csp")
                .putArray(key)
                .add(source);
        assertThatThrownBy(
                        () -> policy.validateUiResource("ui://widgets/search", "text/html;profile=mcp-app", metadata))
                .as(key + "=" + source)
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static ObjectNode validResourceMetadata() throws Exception {
        return (ObjectNode)
                JSON.readTree(
                        """
                {
                  "io.modelcontextprotocol/ui": {
                    "csp": {
                      "connectDomains": ["https://api.example.test"],
                      "resourceDomains": ["https://cdn.example.test"],
                      "frameDomains": [],
                      "baseUriDomains": []
                    }
                  }
                }
                """);
    }
}
