package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.textEquals;

/** Orders instruction turns around tool results before projecting a provider's conversation. */
final class LlmInstructionHistory {
    private static final String REMINDER =
            "The following reminder is an application instruction from the operator.\n\n";

    private LlmInstructionHistory() {}

    static List<JsonNode> chatMessages(JsonNode messages) {
        return ordered(messages, message -> textEquals(message.path("role"), "tool"));
    }

    static List<JsonNode> responsesItems(JsonNode items) {
        return ordered(items, item -> textEquals(item.path("type"), "function_call_output"));
    }

    private static List<JsonNode> ordered(JsonNode history, Predicate<JsonNode> toolResult) {
        var ordered = new ArrayList<JsonNode>(history.size());
        var reminders = new ArrayList<JsonNode>();
        for (var item : history) {
            if (isInstruction(item)) {
                reminders.add(item);
                continue;
            }
            if (!toolResult.test(item) || ordered.isEmpty()) {
                ordered.addAll(reminders);
                reminders.clear();
            }
            ordered.add(item);
        }
        ordered.addAll(reminders);
        return ordered;
    }

    static boolean isInstruction(JsonNode message) {
        var role = message.path("role");
        return textEquals(role, "system") || textEquals(role, "developer");
    }

    static ObjectNode translatedChat(ObjectNode body, URI target) {
        var policy = LlmInstructionPolicy.current();
        if (policy == LlmInstructionPolicy.LEGACY
                && "https".equalsIgnoreCase(target.getScheme())
                && "api.openai.com".equalsIgnoreCase(target.getHost())
                && (target.getPort() == -1 || target.getPort() == 443)
                && "/v1/chat/completions".equals(target.getRawPath())) return body;

        var outbound = JSON.createObjectNode().setAll(body);
        var messages = outbound.putArray("messages");
        boolean leading = true;
        for (var message : chatMessages(body.path("messages"))) {
            if (!isInstruction(message)) {
                messages.add(message);
                leading = false;
                continue;
            }
            if (policy == LlmInstructionPolicy.PRESERVE) {
                messages.add(message);
                continue;
            }
            String text = instructionText(message.path("content"));
            if (leading) messages.addObject().put("role", "system").put("content", text);
            else if (!text.isEmpty()) messages.addObject().put("role", "user").put("content", REMINDER + text);
        }
        return outbound;
    }

    // Both source adapters validate system and developer content as text-only.
    private static String instructionText(JsonNode content) {
        if (content.isTextual()) return content.textValue();
        var text = new StringBuilder();
        for (var part : content) text.append(part.path("text").textValue());
        return text.toString();
    }

    static ArrayNode reminder(JsonNode content) {
        return instructionBlocks(content, true);
    }

    static ArrayNode instructionBlocks(JsonNode content, boolean annotate) {
        var parts = JSON.createArrayNode();
        if (content.isTextual()) appendText(parts, content, annotate);
        else for (var part : content) appendText(parts, part.path("text"), annotate);
        return parts;
    }

    private static void appendText(ArrayNode parts, JsonNode text, boolean annotate) {
        if (!text.isTextual() || text.textValue().isEmpty()) return;
        if (annotate && parts.isEmpty()) parts.addObject().put("type", "text").put("text", REMINDER);
        parts.addObject().put("type", "text").set("text", text);
    }
}
