package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import static icu.funkye.clever.llm.OpenAiChatJson.textEquals;

/** An opt-in policy for the native Claude Messages adapter. */
public record AnthropicPromptCache(String ttl, int maxBreakpoints) {
    static final int PROVIDER_MAX_BREAKPOINTS = 4;

    public AnthropicPromptCache {
        if (!("5m".equals(ttl) || "1h".equals(ttl)) || maxBreakpoints < 1 || maxBreakpoints > 2)
            throw new IllegalArgumentException("Invalid Anthropic prompt cache policy");
    }

    public static AnthropicPromptCache fromStorage(String value) {
        if (value == null) return null;
        var fields = value.split(":", -1);
        if (fields.length != 2) throw new IllegalArgumentException("Invalid stored Anthropic prompt cache policy");
        return new AnthropicPromptCache(fields[0], Integer.parseInt(fields[1]));
    }

    public String storageValue() {
        return ttl + ":" + maxBreakpoints;
    }

    static boolean supportsModel(String adapter, String model) {
        return "anthropic".equals(adapter) && model.startsWith("claude-") && model.length() > "claude-".length();
    }

    static int explicitBreakpoints(JsonNode body) {
        int count = body.has("cache_control") ? 1 : 0;
        count += blockBreakpoints(body.path("tools"));
        count += blockBreakpoints(body.path("system"));
        for (var message : body.path("messages")) {
            var content = message.path("content");
            count += blockBreakpoints(content);
            for (var block : content)
                if (textEquals(block.path("type"), "tool_result")) count += blockBreakpoints(block.path("content"));
        }
        return count;
    }

    private static int blockBreakpoints(JsonNode blocks) {
        int count = 0;
        for (var block : blocks) if (block.has("cache_control")) count++;
        return count;
    }

    static ObjectNode apply(ObjectNode upstream, LlmRegistry.Model model) {
        var policy = model.anthropicPromptCache();
        if (policy == null || !supportsModel("anthropic", model.providerModel()) || explicitBreakpoints(upstream) != 0)
            return upstream;
        var messages = upstream.path("messages");
        var last = messages.path(messages.size() - 1);
        boolean markConversation = last instanceof ObjectNode && eligible(last.path("content"));
        boolean markSystem = eligible(upstream.path("system")) && (!markConversation || policy.maxBreakpoints() == 2);
        if (!markConversation && !markSystem) return upstream;
        var result = upstream.deepCopy();
        if (markSystem) policy.mark(result, "system");
        if (markConversation) policy.mark((ObjectNode) result.path("messages").get(messages.size() - 1), "content");
        return result;
    }

    private static boolean eligible(JsonNode content) {
        if (content.isTextual()) return !content.textValue().isBlank();
        var last = content.path(content.size() - 1);
        return content.isArray()
                && textEquals(last.path("type"), "text")
                && last.path("text").isTextual()
                && !last.path("text").textValue().isBlank();
    }

    private void mark(ObjectNode owner, String field) {
        var content = owner.get(field);
        var last = content.isTextual()
                ? owner.putArray(field).addObject().put("type", "text").put("text", content.textValue())
                : (ObjectNode) content.get(content.size() - 1);
        last.putObject("cache_control").put("type", "ephemeral").put("ttl", ttl);
    }
}
