package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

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
            var role = item.path("role");
            if (textEquals(role, "system") || textEquals(role, "developer")) {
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

    static ArrayNode reminder(JsonNode content) {
        var parts = JSON.createArrayNode();
        if (content.isTextual()) appendReminderText(parts, content);
        else for (var part : content) appendReminderText(parts, part.path("text"));
        return parts;
    }

    private static void appendReminderText(ArrayNode parts, JsonNode text) {
        if (!text.isTextual() || text.textValue().isEmpty()) return;
        if (parts.isEmpty()) parts.addObject().put("type", "text").put("text", REMINDER);
        parts.addObject().put("type", "text").set("text", text);
    }
}
