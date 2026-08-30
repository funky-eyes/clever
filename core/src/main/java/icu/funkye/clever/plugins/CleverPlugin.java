package icu.funkye.clever.plugins;

import java.util.Set;

/** Build-time Java plugin SPI. Runtime/external plugins use a separate MCP adapter in later milestones. */
public interface CleverPlugin {
    String name();

    default String kind() { return getClass().getName(); }
    default String description() { return ""; }
    default String author() { return ""; }
    default String version() { return ""; }
    default Set<PluginHook> hooks() { return Set.of(); }
    default Set<String> tags() { return Set.of(); }
    default PluginMode mode() { return PluginMode.ENFORCE; }
    default int priority() { return 100; }

    default PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
        return PluginDecision.allow(context.arguments());
    }

    default PluginDecision onToolPostInvoke(ToolPostInvokeContext context) {
        return PluginDecision.allow(context.result());
    }
}
