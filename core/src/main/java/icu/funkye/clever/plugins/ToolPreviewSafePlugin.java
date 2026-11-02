package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;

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
}
