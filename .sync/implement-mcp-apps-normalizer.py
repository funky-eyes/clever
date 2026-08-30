from pathlib import Path

ROOT = Path('.')


def write(path: str, content: str) -> None:
    target = ROOT / path
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(content, encoding='utf-8')


def replace(path: str, old: str, new: str) -> None:
    target = ROOT / path
    text = target.read_text(encoding='utf-8')
    if old not in text:
        raise SystemExit(f'missing anchor in {path}: {old[:100]!r}')
    target.write_text(text.replace(old, new, 1), encoding='utf-8')


write('core/src/main/java/icu/funkye/clever/mcpapps/McpAppsMetadataNormalizer.java', '''package icu.funkye.clever.mcpapps;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Normalizes MCP Apps metadata without destroying the original upstream {@code _meta} object.
 * The raw descriptor metadata remains the durable source of truth for federated entities; this
 * class exposes the protocol-neutral extensionMetadata view used by MCP 2026-07-28 and AppBridge.
 */
public final class McpAppsMetadataNormalizer {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String LEGACY_RESOURCE_URI = "ui/resourceUri";

    private McpAppsMetadataNormalizer() {}

    public static ObjectNode normalize(JsonNode existingExtensionMetadata, JsonNode meta) {
        ObjectNode result = existingExtensionMetadata != null && existingExtensionMetadata.isObject()
                ? ((ObjectNode) existingExtensionMetadata).deepCopy()
                : JSON.createObjectNode();

        if (meta == null || !meta.isObject()) return result;
        JsonNode canonical = meta.get("ui");
        JsonNode legacy = meta.get(LEGACY_RESOURCE_URI);

        ObjectNode ui = null;
        if (canonical != null && canonical.isObject()) {
            // Canonical nested _meta.ui is authoritative over a pre-existing UI extension.
            ui = ((ObjectNode) canonical).deepCopy();
        } else {
            JsonNode existingUi = result.get(McpAppsPolicy.EXTENSION_ID);
            if (existingUi != null && existingUi.isObject()) ui = ((ObjectNode) existingUi).deepCopy();
        }

        if (legacy != null && legacy.isTextual() && !legacy.asText().isBlank()) {
            if (ui == null) ui = JSON.createObjectNode();
            // The deprecated flat key is fallback-only. Canonical nested resourceUri wins.
            if (!ui.hasNonNull("resourceUri") || ui.path("resourceUri").asText().isBlank()) {
                ui.put("resourceUri", legacy.asText().trim());
            }
        }

        if (ui != null) result.set(McpAppsPolicy.EXTENSION_ID, ui);
        return result;
    }
}
''')

write('core/src/test/java/icu/funkye/clever/mcpapps/McpAppsMetadataNormalizerTest.java', '''package icu.funkye.clever.mcpapps;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

class McpAppsMetadataNormalizerTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void canonicalUiMetadataBecomesExtensionMetadataAndOtherNamespacesArePreserved() throws Exception {
        ObjectNode existing = (ObjectNode) JSON.readTree("""
                {"com.example/other":{"enabled":true}}
                """);
        ObjectNode meta = (ObjectNode) JSON.readTree("""
                {"ui":{"resourceUri":"ui://widgets/search","audience":["app"]}}
                """);
        ObjectNode normalized = McpAppsMetadataNormalizer.normalize(existing, meta);
        assertThat(normalized.at("/com.example~1other/enabled").asBoolean()).isTrue();
        assertThat(normalized.at("/io.modelcontextprotocol~1ui/resourceUri").asText())
                .isEqualTo("ui://widgets/search");
        assertThat(normalized.at("/io.modelcontextprotocol~1ui/audience/0").asText()).isEqualTo("app");
    }

    @Test
    void legacyFlatResourceUriIsSupportedButCanonicalNestedValueWins() throws Exception {
        ObjectNode legacyOnly = (ObjectNode) JSON.readTree("""
                {"ui/resourceUri":"ui://widgets/legacy"}
                """);
        assertThat(McpAppsMetadataNormalizer.normalize(null, legacyOnly)
                .at("/io.modelcontextprotocol~1ui/resourceUri").asText())
                .isEqualTo("ui://widgets/legacy");

        ObjectNode both = (ObjectNode) JSON.readTree("""
                {"ui":{"resourceUri":"ui://widgets/canonical"},"ui/resourceUri":"ui://widgets/legacy"}
                """);
        assertThat(McpAppsMetadataNormalizer.normalize(null, both)
                .at("/io.modelcontextprotocol~1ui/resourceUri").asText())
                .isEqualTo("ui://widgets/canonical");
    }

    @Test
    void canonicalUiObjectReplacesStaleExistingUiButNotOtherExtensions() throws Exception {
        ObjectNode existing = (ObjectNode) JSON.readTree("""
                {
                  "io.modelcontextprotocol/ui":{"resourceUri":"ui://widgets/stale","old":true},
                  "com.example/other":{"value":7}
                }
                """);
        ObjectNode meta = (ObjectNode) JSON.readTree("""
                {"ui":{"resourceUri":"ui://widgets/fresh"}}
                """);
        ObjectNode normalized = McpAppsMetadataNormalizer.normalize(existing, meta);
        assertThat(normalized.at("/io.modelcontextprotocol~1ui/resourceUri").asText())
                .isEqualTo("ui://widgets/fresh");
        assertThat(normalized.at("/io.modelcontextprotocol~1ui/old").isMissingNode()).isTrue();
        assertThat(normalized.at("/com.example~1other/value").asInt()).isEqualTo(7);
    }

    @Test
    void malformedMetaDoesNotEraseExistingExtensionMetadata() throws Exception {
        ObjectNode existing = (ObjectNode) JSON.readTree("""
                {"io.modelcontextprotocol/ui":{"resourceUri":"ui://widgets/local"}}
                """);
        ObjectNode malformed = (ObjectNode) JSON.readTree("""
                {"ui":"not-an-object","ui/resourceUri":12}
                """);
        assertThat(McpAppsMetadataNormalizer.normalize(existing, malformed)).isEqualTo(existing);
        assertThat(McpAppsMetadataNormalizer.normalize(existing, null)).isEqualTo(existing);
    }

    @Test
    void normalizerNeverMutatesCallerOwnedTrees() throws Exception {
        ObjectNode existing = (ObjectNode) JSON.readTree("""
                {"com.example/other":{"value":1}}
                """);
        ObjectNode meta = (ObjectNode) JSON.readTree("""
                {"ui":{"resourceUri":"ui://widgets/a"}}
                """);
        ObjectNode normalized = McpAppsMetadataNormalizer.normalize(existing, meta);
        normalized.withObject("com.example/other").put("value", 2);
        normalized.withObject(McpAppsPolicy.EXTENSION_ID).put("resourceUri", "ui://widgets/b");
        assertThat(existing.at("/com.example~1other/value").asInt()).isEqualTo(1);
        assertThat(meta.at("/ui/resourceUri").asText()).isEqualTo("ui://widgets/a");
    }
}
''')

service = 'core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java'
replace(service,
'''import icu.funkye.clever.observability.PlatformRuntimeMetrics;\n''',
'''import icu.funkye.clever.observability.PlatformRuntimeMetrics;\nimport icu.funkye.clever.mcpapps.McpAppsMetadataNormalizer;\n''')
replace(service,
'''        if (tool.annotations() != null) node.set("annotations", tool.annotations()); if (tool.meta() != null) node.set("_meta", tool.meta()); return node;\n    }\n''',
'''        if (tool.annotations() != null) node.set("annotations", tool.annotations());\n        if (tool.meta() != null) node.set("_meta", tool.meta());\n        setExtensionMetadata(node, null, tool.meta());\n        return node;\n    }\n''')
replace(service,
'''        if (tool.outputSchema() != null) node.set("outputSchema", tool.outputSchema()); if (tool.annotations() != null) node.set("annotations", tool.annotations()); return node;\n    }\n''',
'''        if (tool.outputSchema() != null) node.set("outputSchema", tool.outputSchema());\n        if (tool.annotations() != null) node.set("annotations", tool.annotations());\n        setExtensionMetadata(node, tool.extensionMetadata(), null);\n        return node;\n    }\n''')
replace(service,
'''        if (resource.description() != null) node.put("description", resource.description()); if (resource.mimeType() != null) node.put("mimeType", resource.mimeType());\n        if (resource.meta() != null) node.set("_meta", resource.meta()); return node;\n    }\n''',
'''        if (resource.description() != null) node.put("description", resource.description()); if (resource.mimeType() != null) node.put("mimeType", resource.mimeType());\n        if (resource.meta() != null) node.set("_meta", resource.meta());\n        setExtensionMetadata(node, null, resource.meta());\n        return node;\n    }\n''')
replace(service,
'''        if (resource.description() != null) node.put("description", resource.description()); if (resource.mimeType() != null) node.put("mimeType", resource.mimeType()); return node;\n    }\n\n    private static ObjectNode promptJson(PromptRecord prompt) {\n''',
'''        if (resource.description() != null) node.put("description", resource.description()); if (resource.mimeType() != null) node.put("mimeType", resource.mimeType());\n        setExtensionMetadata(node, resource.extensionMetadata(), null);\n        return node;\n    }\n\n    private static void setExtensionMetadata(ObjectNode descriptor, JsonNode existing, JsonNode meta) {\n        ObjectNode normalized = McpAppsMetadataNormalizer.normalize(existing, meta);\n        if (!normalized.isEmpty()) descriptor.set("extensionMetadata", normalized);\n    }\n\n    private static ObjectNode promptJson(PromptRecord prompt) {\n''')
