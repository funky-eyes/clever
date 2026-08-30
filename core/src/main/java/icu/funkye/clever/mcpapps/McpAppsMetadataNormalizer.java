package icu.funkye.clever.mcpapps;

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
