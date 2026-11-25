package icu.funkye.clever.plugins;

import icu.funkye.clever.upstream.McpUpstreamClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class ExternalMcpPluginSettings {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    private ExternalMcpPluginSettings() {}

    public static List<CleverPlugin> fromSystem(McpUpstreamClient upstream) {
        return parse(icu.funkye.clever.config.RuntimeSettings.getenv("CLEVER_EXTERNAL_MCP_PLUGINS_JSON"), upstream);
    }

    static List<CleverPlugin> parse(String raw, McpUpstreamClient upstream) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            JsonNode root = JSON.readTree(raw);
            if (!root.isArray())
                throw new IllegalArgumentException("CLEVER_EXTERNAL_MCP_PLUGINS_JSON must be a JSON array");
            List<CleverPlugin> out = new ArrayList<>();
            for (JsonNode n : root) {
                if (!n.isObject()) throw new IllegalArgumentException("external plugin entry must be an object");
                rejectSecretFields(n);
                Set<PluginHook> hooks = new HashSet<>();
                JsonNode hs = n.get("hooks");
                if (hs == null || !hs.isArray())
                    throw new IllegalArgumentException("external plugin hooks must be an array");
                for (JsonNode h : hs) {
                    if (!h.isTextual()) throw new IllegalArgumentException("external plugin hook must be text");
                    hooks.add(PluginHook.parse(h.asText()));
                }
                PluginMode mode = PluginMode.parse(text(n, "mode", false));
                if (mode == null) mode = PluginMode.ENFORCE;
                Set<String> tags = new HashSet<>();
                JsonNode ts = n.get("tags");
                if (ts != null) {
                    if (!ts.isArray()) throw new IllegalArgumentException("external plugin tags must be an array");
                    for (JsonNode tag : ts) {
                        if (!tag.isTextual()) throw new IllegalArgumentException("external plugin tag must be text");
                        tags.add(tag.asText());
                    }
                }
                int priority = 100;
                JsonNode priorityNode = n.get("priority");
                if (priorityNode != null) {
                    if (!priorityNode.isIntegralNumber() || !priorityNode.canConvertToInt()) {
                        throw new IllegalArgumentException("external plugin priority must be an integer");
                    }
                    priority = priorityNode.intValue();
                }
                out.add(new ExternalMcpPlugin(
                        text(n, "name", true),
                        text(n, "description", false),
                        text(n, "version", false),
                        text(n, "url", true),
                        mode,
                        priority,
                        hooks,
                        tags,
                        upstream));
            }
            return List.copyOf(out);
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/ExternalMcpPluginSettings.java:72", e);
            throw e;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/ExternalMcpPluginSettings.java:76", e);
            throw new IllegalArgumentException("Invalid CLEVER_EXTERNAL_MCP_PLUGINS_JSON", e);
        }
    }

    private static void rejectSecretFields(JsonNode n) {
        for (String f : List.of(
                "headers",
                "addHeaders",
                "authorization",
                "token",
                "secret",
                "password",
                "apiKey",
                "oauth",
                "oauthConfig"))
            if (n.has(f))
                throw new IllegalArgumentException(
                        "external plugin config must not embed credentials or headers: " + f);
    }

    private static String text(JsonNode n, String field, boolean required) {
        JsonNode v = n.get(field);
        if (v == null || v.isNull()) {
            if (required) throw new IllegalArgumentException("external plugin " + field + " is required");
            return null;
        }
        if (!v.isTextual()) throw new IllegalArgumentException("external plugin " + field + " must be text");
        String s = v.asText().trim();
        if (required && s.isEmpty()) throw new IllegalArgumentException("external plugin " + field + " is required");
        return s;
    }
}
