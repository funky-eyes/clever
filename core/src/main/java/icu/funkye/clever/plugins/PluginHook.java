package icu.funkye.clever.plugins;

import java.util.Locale;

public enum PluginHook {
    MCP_PRE_REQUEST("mcp_pre_request"),
    PROMPT_PRE_FETCH("prompt_pre_fetch"),
    PROMPT_POST_FETCH("prompt_post_fetch"),
    TOOL_PRE_INVOKE("tool_pre_invoke"),
    TOOL_POST_INVOKE("tool_post_invoke"),
    TOOL_PREVIEW("tool_preview"),
    RESOURCE_PRE_FETCH("resource_pre_fetch"),
    RESOURCE_POST_FETCH("resource_post_fetch"),
    AGENT_PRE_INVOKE("agent_pre_invoke"),
    AGENT_POST_INVOKE("agent_post_invoke"),
    HTTP_PRE_REQUEST("http_pre_request"),
    HTTP_AUTH_RESOLVE_USER("http_auth_resolve_user"),
    HTTP_AUTH_CHECK_PERMISSION("http_auth_check_permission"),
    HTTP_POST_REQUEST("http_post_request");

    private final String wireName;

    PluginHook(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    public static PluginHook parse(String value) {
        if (value == null || value.isBlank()) return null;
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        for (PluginHook hook : values()) if (hook.wireName.equals(normalized)) return hook;
        throw new IllegalArgumentException("unknown plugin hook: " + value);
    }
}
