from pathlib import Path

ROOT = Path('.')

def write(path: str, content: str) -> None:
    target = ROOT / path
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(content, encoding='utf-8')

write('core/src/main/java/icu/funkye/clever/mcpapps/McpAppsPolicy.java', '''package icu.funkye.clever.mcpapps;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Security policy for the MCP Apps UI extension. This class is intentionally storage-neutral so the same
 * validation is reused by local catalog writes, federation ingest and future AppBridge session creation.
 */
public final class McpAppsPolicy {
    public static final String EXTENSION_ID = "io.modelcontextprotocol/ui";
    public static final String EXTENSION_VERSION = "2026-01-26";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> AUDIENCES = Set.of("model", "app");
    private static final Set<String> SANDBOX = Set.of(
            "allow-downloads", "allow-forms", "allow-modals", "allow-popups", "allow-scripts");
    private static final Set<String> BRIDGE_METHODS = Set.of(
            "tools/call", "resources/read", "notifications/message", "ping");
    private static final Set<String> CSP_KEYS = Set.of(
            "baseUriDomains", "connectDomains", "frameDomains", "resourceDomains");
    private static final Set<String> FORBIDDEN_CSP = Set.of(
            "*", "javascript:", "file:", "data:", "'unsafe-inline'", "'unsafe-eval'");
    private static final Pattern PERMISSION = Pattern.compile("[a-z][a-z0-9-]*");

    private final boolean enabled;

    public McpAppsPolicy(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean enabled() {
        return enabled;
    }

    public ObjectNode capability() {
        if (!enabled) return JSON.createObjectNode();
        ObjectNode ui = JSON.createObjectNode();
        ui.put("version", EXTENSION_VERSION);
        ui.putObject("resources").putArray("schemes").add("ui://");
        ArrayNode methods = ui.putObject("bridge").putArray("methods");
        BRIDGE_METHODS.stream().sorted().forEach(methods::add);
        return ui;
    }

    public void validateToolExtensionMetadata(JsonNode extensionMetadata) {
        JsonNode ui = uiMetadata(extensionMetadata, false);
        if (ui == null) return;
        requireEnabled();
        JsonNode audience = ui.get("audience");
        if (audience != null) {
            if (!audience.isArray() || audience.isEmpty()) {
                throw new IllegalArgumentException("MCP Apps audience must be a non-empty array");
            }
            for (JsonNode value : audience) {
                if (!value.isTextual() || !AUDIENCES.contains(value.asText())) {
                    throw new IllegalArgumentException("MCP Apps audience entries must be model or app");
                }
            }
        }
        JsonNode resourceUri = ui.get("resourceUri");
        if (resourceUri != null && (!resourceUri.isTextual() || !validUiUri(resourceUri.asText()))) {
            throw new IllegalArgumentException("MCP Apps resourceUri must be a valid ui:// URI");
        }
    }

    public void validateUiResource(String uri, String mimeType, JsonNode extensionMetadata) {
        if (uri == null || !uri.toLowerCase(Locale.ROOT).startsWith("ui://")) return;
        requireEnabled();
        if (!validUiUri(uri)) throw new IllegalArgumentException("MCP Apps resource URI must be a valid ui:// URI");
        if (!isMcpAppHtml(mimeType)) {
            throw new IllegalArgumentException("ui:// resources require text/html;profile=mcp-app");
        }
        JsonNode ui = uiMetadata(extensionMetadata, true);
        JsonNode csp = ui.get("csp");
        if (csp == null || !csp.isObject() || csp.isEmpty()) {
            throw new IllegalArgumentException("MCP Apps UI metadata requires a non-empty csp object");
        }
        validateCsp(csp);
        JsonNode sandbox = ui.get("sandbox");
        if (sandbox == null || !sandbox.isArray() || sandbox.isEmpty()) {
            throw new IllegalArgumentException("MCP Apps UI metadata requires a non-empty sandbox array");
        }
        for (JsonNode token : sandbox) {
            if (!token.isTextual() || !SANDBOX.contains(token.asText())) {
                throw new IllegalArgumentException("unsupported MCP Apps sandbox token: " + token.asText(""));
            }
        }
        JsonNode permissions = ui.get("permissions");
        if (permissions != null) {
            if (!permissions.isArray()) throw new IllegalArgumentException("MCP Apps permissions must be an array");
            for (JsonNode token : permissions) {
                if (!token.isTextual() || !PERMISSION.matcher(token.asText()).matches()) {
                    throw new IllegalArgumentException("invalid MCP Apps permission token");
                }
            }
        }
    }

    public boolean modelVisible(JsonNode extensionMetadata) {
        JsonNode ui = uiMetadata(extensionMetadata, false);
        if (ui == null || !ui.has("audience")) return true;
        JsonNode audience = ui.get("audience");
        if (!audience.isArray()) return false;
        for (JsonNode value : audience) if (value.isTextual() && "model".equals(value.asText())) return true;
        return false;
    }

    public boolean appVisible(JsonNode extensionMetadata) {
        JsonNode ui = uiMetadata(extensionMetadata, false);
        if (ui == null || !ui.has("audience")) return false;
        JsonNode audience = ui.get("audience");
        if (!audience.isArray()) return false;
        for (JsonNode value : audience) if (value.isTextual() && "app".equals(value.asText())) return true;
        return false;
    }

    private void requireEnabled() {
        if (!enabled) throw new IllegalArgumentException("MCP Apps support is disabled");
    }

    private static JsonNode uiMetadata(JsonNode extensionMetadata, boolean required) {
        if (extensionMetadata == null || extensionMetadata.isNull() || extensionMetadata.isMissingNode()) {
            if (required) throw new IllegalArgumentException("MCP Apps extensionMetadata is required");
            return null;
        }
        if (!extensionMetadata.isObject()) throw new IllegalArgumentException("extensionMetadata must be an object");
        JsonNode ui = extensionMetadata.get(EXTENSION_ID);
        if (ui == null || ui.isNull()) {
            if (required) throw new IllegalArgumentException("MCP Apps UI extension metadata is required");
            return null;
        }
        if (!ui.isObject()) throw new IllegalArgumentException("MCP Apps UI extension metadata must be an object");
        return ui;
    }

    private static void validateCsp(JsonNode csp) {
        csp.fieldNames().forEachRemaining(key -> {
            if (!CSP_KEYS.contains(key)) throw new IllegalArgumentException("unsupported MCP Apps CSP key: " + key);
            JsonNode values = csp.get(key);
            if (!values.isArray()) throw new IllegalArgumentException("MCP Apps CSP domain lists must be arrays");
            for (JsonNode value : values) {
                if (!value.isTextual()) throw new IllegalArgumentException("MCP Apps CSP sources must be strings");
                validateCspSource(value.asText());
            }
        });
    }

    private static void validateCspSource(String raw) {
        String value = raw == null ? "" : raw.trim();
        String lower = value.toLowerCase(Locale.ROOT);
        if (value.isEmpty() || FORBIDDEN_CSP.contains(lower)) {
            throw new IllegalArgumentException("forbidden MCP Apps CSP source: " + value);
        }
        URI uri;
        try { uri = URI.create(value); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException("invalid MCP Apps CSP source", e); }
        String scheme = uri.getScheme();
        if (scheme == null || !("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException("MCP Apps CSP sources must use http or https");
        }
        if (uri.getHost() == null || uri.getHost().isBlank() || uri.getUserInfo() != null) {
            throw new IllegalArgumentException("invalid MCP Apps CSP source authority");
        }
    }

    private static boolean validUiUri(String raw) {
        if (raw == null || raw.isBlank()) return false;
        try {
            URI uri = URI.create(raw);
            return "ui".equalsIgnoreCase(uri.getScheme())
                    && ((uri.getHost() != null && !uri.getHost().isBlank())
                    || (uri.getPath() != null && !uri.getPath().isBlank()));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean isMcpAppHtml(String mimeType) {
        if (mimeType == null || mimeType.isBlank()) return false;
        String[] parts = mimeType.split(";");
        if (!"text/html".equalsIgnoreCase(parts[0].trim())) return false;
        for (int i = 1; i < parts.length; i++) {
            String parameter = parts[i].trim();
            int equals = parameter.indexOf('=');
            if (equals <= 0) continue;
            String key = parameter.substring(0, equals).trim();
            String value = parameter.substring(equals + 1).trim();
            if ("profile".equalsIgnoreCase(key) && "mcp-app".equalsIgnoreCase(value)) return true;
        }
        return false;
    }
}
''')

write('core/src/test/java/icu/funkye/clever/mcpapps/McpAppsPolicyTest.java', '''package icu.funkye.clever.mcpapps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
''')
