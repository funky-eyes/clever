package icu.funkye.clever.mcpapps;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Normalizes MCP Apps metadata without destroying the original upstream {@code _meta} object.
 * The raw descriptor metadata remains the durable source of truth for federated entities; this
 * class exposes the protocol-neutral extensionMetadata view used by MCP 2026-07-28 and AppBridge.
 */
public final class McpAppsMetadataNormalizer {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String LEGACY_RESOURCE_URI = "ui/resourceUri";
    private static final String DURABLE_EXTENSION_METADATA = "io.clever/extensionMetadata";

    private McpAppsMetadataNormalizer() {}

    public static ObjectNode normalize(JsonNode existingExtensionMetadata, JsonNode meta) {
        ObjectNode result = JSON.createObjectNode();

        // Federation ingest persists protocol-neutral extensionMetadata inside the raw _meta envelope so it survives
        // RegistryStore round-trips without adding provider-specific schema columns. Recover that durable copy first.
        if (meta != null && meta.isObject()) {
            JsonNode durable = meta.get(DURABLE_EXTENSION_METADATA);
            if (durable != null) {
                if (durable.isObject()) {
                    result.setAll(((ObjectNode) durable).deepCopy());
                } else {
                    // This field is written by Clever as an object. Preserve corruption as malformed UI metadata so
                    // audience checks fail closed instead of silently degrading to the permissive "metadata omitted"
                    // case.
                    result.set(McpAppsPolicy.EXTENSION_ID, durable.deepCopy());
                }
            }
        }

        // A descriptor's current top-level extensionMetadata is newer than the durable snapshot copy. Merge by
        // namespace so unrelated extensions survive, while explicitly supplied namespaces replace stale durable ones.
        if (existingExtensionMetadata != null) {
            if (existingExtensionMetadata.isObject()) {
                result.setAll(((ObjectNode) existingExtensionMetadata).deepCopy());
            } else {
                // extensionMetadata is protocol-neutral object metadata. A scalar/array/null value is malformed input;
                // retain it as an invalid UI extension sentinel so audience and resource policy fail closed.
                result.set(McpAppsPolicy.EXTENSION_ID, existingExtensionMetadata.deepCopy());
            }
        }

        if (meta == null || !meta.isObject()) return result;
        JsonNode canonical = meta.get("ui");
        JsonNode legacy = meta.get(LEGACY_RESOURCE_URI);

        ObjectNode ui = null;
        if (canonical != null) {
            // Canonical nested _meta.ui is authoritative even when malformed. Preserve an explicit scalar/array/null
            // in the normalized view so McpAppsPolicy can reject it (and visibility can fail closed) instead of
            // silently degrading malformed security metadata into the permissive "metadata omitted" default.
            if (!canonical.isObject()) {
                result.set(McpAppsPolicy.EXTENSION_ID, canonical.deepCopy());
                return result;
            }
            ui = ((ObjectNode) canonical).deepCopy();
        } else {
            JsonNode existingUi = result.get(McpAppsPolicy.EXTENSION_ID);
            if (existingUi != null) {
                // Protocol-neutral metadata has higher precedence than the deprecated flat fallback. If it is
                // malformed,
                // preserve it for policy rejection rather than healing it with legacy metadata.
                if (!existingUi.isObject()) return result;
                ui = ((ObjectNode) existingUi).deepCopy();
            }
        }

        if (legacy != null && legacy.isTextual() && !legacy.asText().isBlank()) {
            if (ui == null) ui = JSON.createObjectNode();
            // Deprecated flat metadata is fallback-only. The mere presence of canonical/existing resourceUri is
            // authoritative even when null, blank or otherwise malformed; preserve it so policy can fail closed.
            if (!ui.has("resourceUri")) {
                ui.put("resourceUri", legacy.asText().trim());
            }
        }

        if (ui != null) result.set(McpAppsPolicy.EXTENSION_ID, ui);
        return result;
    }
}
