package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;

/**
 * Explicit opt-in contract for trusted in-process Java Tool-preview plugins.
 *
 * <p>Implementations must declare {@code PluginHook.TOOL_PREVIEW} in hooks().
 * Preview callbacks must not dispatch HTTP requests, mutate durable state or
 * invoke a real Tool. The SPI is a trust contract, not a Java sandbox:
 * operators must review installed plugins. Remote MCP adapters and ordinary
 * Tool pre-invoke plugins never receive this callback.</p>
 */
public interface ToolPreviewSafePlugin extends CleverPlugin {
    PluginDecision onToolPreview(ToolPreInvokeContext context);

    default PluginDecision onToolPreview(ToolPreInvokeContext context, JsonNode config) {
        return onToolPreview(context);
    }

    /**
     * Opt-in preview-only header metadata for a trusted plugin. Existing plugin
     * implementations keep their previous callback contract unchanged.
     *
     * <p>The header map is immutable, bounded and allowlisted; values are
     * supplied by the caller and must never be treated as authenticated team
     * identity or an authorization grant. A null config denotes an unbound
     * plugin execution, preserving the one-argument SPI behavior.</p>
     */
    default PluginDecision onToolPreview(ToolPreInvokeContext context, JsonNode config,
                                        Map<String, String> previewHeaders) {
        return config == null ? onToolPreview(context) : onToolPreview(context, config);
    }
}
