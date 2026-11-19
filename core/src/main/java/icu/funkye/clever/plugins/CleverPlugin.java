package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Set;

/** Build-time Java plugin SPI. Runtime/external plugins use the same bounded pipeline through adapters. */
public interface CleverPlugin {
    String name();

    default String kind() {
        return getClass().getName();
    }

    default String description() {
        return "";
    }

    default String author() {
        return "";
    }

    default String version() {
        return "";
    }

    default Set<PluginHook> hooks() {
        return Set.of();
    }

    /**
     * Descriptive plugin tags. The {@code security} tag activates resource identity/type immutability guards but
     * does not grant terminal execution ordering. Final resource policy ordering is reserved for trusted in-process
     * plugins implementing {@link ResourcePolicyBoundary}; external/runtime plugins cannot obtain that position by
     * choosing a tag. Security-tagged resource plugins still must not weaken protected URI or MIME identity fields.
     */
    default Set<String> tags() {
        return Set.of();
    }

    default PluginMode mode() {
        return PluginMode.ENFORCE;
    }

    default int priority() {
        return 100;
    }

    /** Return safe validation messages for a complete per-team/per-tool config object. */
    default List<String> validateToolBindingConfig(JsonNode config) {
        return config != null && config.isObject() ? List.of() : List.of("config must be a JSON object");
    }

    default PluginDecision onMcpPreRequest(McpPreRequestContext context) {
        return PluginDecision.allow(null);
    }

    default PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
        return PluginDecision.allow(context.arguments());
    }

    /** Per-team/per-tool binding entry point. Existing plugins remain source-compatible. */
    default PluginDecision onToolPreInvoke(ToolPreInvokeContext context, JsonNode config) {
        return onToolPreInvoke(context);
    }

    default PluginDecision onToolPostInvoke(ToolPostInvokeContext context) {
        return PluginDecision.allow(context.result());
    }

    /** Per-team/per-tool binding entry point. Existing plugins remain source-compatible. */
    default PluginDecision onToolPostInvoke(ToolPostInvokeContext context, JsonNode config) {
        return onToolPostInvoke(context);
    }

    /** Per-team/per-agent binding validation. Default keeps existing plugin validators source-compatible. */
    default List<String> validateAgentBindingConfig(JsonNode config) {
        return validateToolBindingConfig(config);
    }

    /**
     * Optional post-invoke gateway action. attempt is the number of retries already performed (0 after the
     * initial attempt). The default never retries, keeping existing plugins source-compatible.
     */
    default ToolRetryDirective onToolRetry(ToolPostInvokeContext context, int attempt, JsonNode config) {
        return ToolRetryDirective.none();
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

    default PluginDecision onAgentPreInvoke(AgentPreInvokeContext context, JsonNode config) {
        return onAgentPreInvoke(context);
    }

    default PluginDecision onAgentPostInvoke(AgentPostInvokeContext context) {
        return PluginDecision.allow(context.response());
    }

    default PluginDecision onAgentPostInvoke(AgentPostInvokeContext context, JsonNode config) {
        return onAgentPostInvoke(context);
    }

    default PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
        return PluginDecision.allow(context.headers());
    }

    default PluginDecision onHttpPostRequest(HttpPostRequestContext context) {
        return PluginDecision.allow(context.responseHeaders());
    }
}
