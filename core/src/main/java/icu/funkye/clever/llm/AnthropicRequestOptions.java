package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import icu.funkye.clever.routing.GatewayRequest;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.OpenAiChatJson.textEquals;

/** Bounded client protocol options used only on the native Anthropic wire. */
record AnthropicRequestOptions(String beta, boolean betaQuery) {
    static final AnthropicRequestOptions STABLE = new AnthropicRequestOptions(null, false);
    static final Set<String> BETA_FIELDS = Set.of("thinking", "context_management", "output_config");
    private static final Pattern BETA_VALUE = Pattern.compile("[ \\t]*[A-Za-z0-9][A-Za-z0-9._-]{0,127}[ \\t]*");
    private static final Set<String> EFFORT = Set.of("low", "medium", "high", "xhigh", "max");

    static AnthropicRequestOptions read(GatewayRequest request) {
        var versions = request.headerValues("anthropic-version");
        if (!versions.isEmpty() && !versions.equals(List.of(AnthropicMessages.VERSION)))
            throw Failure.invalid(null, "Unsupported anthropic-version.");
        var values = request.headerValues("anthropic-beta");
        var query = request.queryParams().get("beta");
        if (query != null && !query.equals(List.of("true")) && !query.equals(List.of("false")))
            throw Failure.invalid(null, "Invalid Anthropic beta query option.");
        if (values.size() > 32 || values.stream().mapToLong(String::length).sum() + values.size() > 2048)
            throw Failure.invalid(null, "Invalid anthropic-beta list.");
        String beta = values.isEmpty() ? null : String.join(",", values);
        if (beta != null) {
            var items = beta.split(",", -1);
            if (items.length > 32) throw Failure.invalid(null, "Invalid anthropic-beta list.");
            for (var item : items) {
                if (!BETA_VALUE.matcher(item).matches()) throw Failure.invalid(null, "Invalid anthropic-beta list.");
            }
        }
        return new AnthropicRequestOptions(beta, List.of("true").equals(query));
    }

    boolean enabled() {
        return beta != null || betaQuery;
    }

    String endpoint(String path) {
        return betaQuery ? path + "?beta=true" : path;
    }

    static void validateBody(JsonNode body) {
        if (body.has("thinking")) {
            var thinking = body.path("thinking");
            var type = thinking.path("type");
            var display = thinking.path("display");
            boolean budget = textEquals(type, "enabled");
            if (!thinking.isObject()
                    || !Set.of("type", "budget_tokens", "display").containsAll(thinking.propertyNames())
                    || !(budget || textEquals(type, "adaptive") || textEquals(type, "disabled"))
                    || budget != thinking.has("budget_tokens")
                    || (budget
                            && (!thinking.path("budget_tokens").isIntegralNumber()
                                    || !thinking.path("budget_tokens").canConvertToInt()
                                    || thinking.path("budget_tokens").intValue() < 1024))
                    || (thinking.has("display")
                            && !textEquals(display, "summarized")
                            && !textEquals(display, "omitted")))
                throw Failure.invalid("thinking", "Invalid thinking configuration.");
        }
        if (body.has("output_config")) {
            var config = body.path("output_config");
            var effort = config.path("effort");
            if (!config.isObject()
                    || !Set.of("effort").containsAll(config.propertyNames())
                    || (config.has("effort") && (!effort.isTextual() || !EFFORT.contains(effort.textValue()))))
                throw Failure.invalid("output_config", "Invalid output effort configuration.");
        }
        if (body.has("context_management")) {
            var config = body.path("context_management");
            var edits = config.path("edits");
            if (!config.isObject()
                    || !Set.of("edits").containsAll(config.propertyNames())
                    || !edits.isArray()
                    || edits.size() > 16)
                throw Failure.invalid("context_management", "Expected a bounded list of context edits.");
            for (var edit : edits) {
                var type = edit.path("type");
                if (!edit.isObject()
                        || !type.isTextual()
                        || type.textValue().isEmpty()
                        || type.textValue().length() > 64)
                    throw Failure.invalid("context_management", "Invalid context edit.");
            }
        }
    }

    static boolean thinkingBlock(JsonNode block) {
        if (textEquals(block.path("type"), "thinking")) {
            return Set.of("type", "thinking", "signature").containsAll(block.propertyNames())
                    && block.path("thinking").isTextual()
                    && block.path("signature").isTextual();
        }
        return textEquals(block.path("type"), "redacted_thinking")
                && Set.of("type", "data").containsAll(block.propertyNames())
                && block.path("data").isTextual();
    }
}
