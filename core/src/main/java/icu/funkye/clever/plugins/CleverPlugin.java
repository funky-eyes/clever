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

    default PluginDecision onMcpPreRequest(McpPreRequestContext context) {
        return PluginDecision.allow(null);
    }

    default PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
        return PluginDecision.allow(context.arguments());
    }

    default PluginDecision onToolPostInvoke(ToolPostInvokeContext context) {
        return PluginDecision.allow(context.result());
    }

    default PluginDecision onPromptPreFetch(PromptPreFetchContext context) {
        return PluginDecision.allow(context.arguments());
    }

    default PluginDecision onPromptPostFetch(PromptPostFetchContext context) {
        return PluginDecision.allow(context.result());
    }

    default PluginDecision onResourcePreFetch(ResourcePreFetchContext context) {
        return PluginDecision.allow(context.payload());
    }

    default PluginDecision onResourcePostFetch(ResourcePostFetchContext context) {
        return PluginDecision.allow(context.content());
    }

    default PluginDecision onAgentPreInvoke(AgentPreInvokeContext context) {
        return PluginDecision.allow(context.mutablePayload());
    }

    default PluginDecision onAgentPostInvoke(AgentPostInvokeContext context) {
        return PluginDecision.allow(context.response());
    }

    default PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
        return PluginDecision.allow(context.headers());
    }

    default PluginDecision onHttpPostRequest(HttpPostRequestContext context) {
        return PluginDecision.allow(context.responseHeaders());
    }
}
