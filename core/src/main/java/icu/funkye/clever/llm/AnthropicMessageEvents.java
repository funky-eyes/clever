package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashSet;
import java.util.Set;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.textEquals;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.UPSTREAM_ERROR;

/** Validates event order and relays native Anthropic events without OpenAI projection. */
final class AnthropicMessageEvents implements AnthropicOutputEvents {
    private static final byte[] INVALID = AnthropicMessages.frame(
            "error", AnthropicMessages.error(502, "The model provider stream was interrupted."));
    private static final byte[] TIMEOUT =
            AnthropicMessages.frame("error", AnthropicMessages.error(504, "The model provider timed out."));
    private final String alias;
    private final Set<String> tools;
    private final LlmUsageAttempt usage;
    private final boolean beta;
    private final ObjectNode reported = JSON.createObjectNode();
    private final HashSet<String> toolIds = new HashSet<>();
    private boolean started;
    private boolean stopped;
    private int nextIndex;
    private String block;
    private StringBuilder arguments;
    private boolean emptyToolInput;
    private boolean signatureSeen;
    private LlmStreamOutcome terminal;
    private volatile LlmUsageStore.Counts counts;

    AnthropicMessageEvents(String alias, Set<String> tools, LlmUsageAttempt usage, boolean beta) {
        this.alias = alias;
        this.tools = tools;
        this.usage = usage;
        this.beta = beta;
    }

    @Override
    public LlmStreamOutcome terminal() {
        return terminal;
    }

    @Override
    public LlmUsageStore.Counts counts() {
        return counts;
    }

    @Override
    public byte[] error(boolean timeout) {
        return failureFrame(timeout);
    }

    static byte[] failureFrame(boolean timeout) {
        return timeout ? TIMEOUT : INVALID;
    }

    @Override
    public byte[] project(byte[] data) {
        var event = OpenAiChatJson.object(data);
        if (event == null || !event.path("type").isTextual()) throw Failure.provider();
        String type = event.path("type").textValue();
        if (!started && "ping".equals(type)) return null;
        if (!started && !"message_start".equals(type)) throw Failure.provider();
        switch (type) {
            case "message_start" -> start(event);
            case "content_block_start" -> blockStart(event);
            case "content_block_delta" -> delta(event);
            case "content_block_stop" -> blockStop(event);
            case "message_delta" -> messageDelta(event);
            case "message_stop" -> {
                if (!stopped || block != null) throw Failure.provider();
                terminal = SUCCESS;
            }
            case "ping" -> {}
            case "error" -> {
                terminal = UPSTREAM_ERROR;
                return INVALID;
            }
            default -> throw Failure.provider();
        }
        return AnthropicMessages.frame(type, event);
    }

    private void start(ObjectNode event) {
        if (started) throw Failure.provider();
        var message = AnthropicMessages.message(event.path("message"), alias);
        if (!message.path("content").isEmpty() || !message.path("stop_reason").isNull()) throw Failure.provider();
        updateUsage(message.path("usage"));
        started = true;
    }

    private void blockStart(ObjectNode event) {
        if (stopped || block != null || nextIndex >= 512) throw Failure.provider();
        index(event);
        var value = event.path("content_block");
        if (!AnthropicMessages.responseBlock(value, tools) && !(beta && AnthropicRequestOptions.thinkingBlock(value)))
            throw Failure.provider();
        block = value.path("type").textValue();
        if ("tool_use".equals(block)) {
            if (!toolIds.add(value.path("id").textValue())) throw Failure.provider();
            emptyToolInput = value.path("input").isEmpty();
            content();
        } else if ("text".equals(block) && !value.path("text").textValue().isEmpty()) content();
        signatureSeen =
                "thinking".equals(block) && !value.path("signature").textValue().isEmpty();
    }

    private void delta(ObjectNode event) {
        if (stopped || block == null) throw Failure.provider();
        index(event);
        var delta = event.path("delta");
        if ("text".equals(block)
                && textEquals(delta.path("type"), "text_delta")
                && delta.path("text").isTextual()) {
            if (!delta.path("text").textValue().isEmpty()) content();
            return;
        }
        if ("thinking".equals(block) && !signatureSeen) {
            if (textEquals(delta.path("type"), "thinking_delta")
                    && delta.path("thinking").isTextual()) return;
            if (textEquals(delta.path("type"), "signature_delta") && OpenAiChatJson.nonempty(delta.path("signature"))) {
                signatureSeen = true;
                return;
            }
        }
        var json = delta.path("partial_json");
        if (!"tool_use".equals(block)
                || !emptyToolInput
                || !textEquals(delta.path("type"), "input_json_delta")
                || !json.isTextual()) throw Failure.provider();
        if (arguments == null) arguments = new StringBuilder();
        if (json.textValue().length() > 128 * 1024 - arguments.length()) throw Failure.provider();
        arguments.append(json.textValue());
    }

    private void blockStop(ObjectNode event) {
        if (stopped || block == null) throw Failure.provider();
        index(event);
        if ("thinking".equals(block) && !signatureSeen) throw Failure.provider();
        if (arguments != null
                && OpenAiChatJson.object(arguments.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8))
                        == null) throw Failure.provider();
        arguments = null;
        block = null;
        nextIndex++;
    }

    private void messageDelta(ObjectNode event) {
        if (stopped
                || block != null
                || !AnthropicMessages.stopReason(event.path("delta").path("stop_reason"))) throw Failure.provider();
        updateUsage(event.path("usage"));
        stopped = true;
    }

    private void updateUsage(JsonNode update) {
        if (!(update instanceof ObjectNode object)
                || !update.path("output_tokens").isIntegralNumber()) throw Failure.provider();
        reported.setAll(object);
        counts = AnthropicMessages.counts(reported);
    }

    private void index(JsonNode event) {
        var value = event.path("index");
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() != nextIndex)
            throw Failure.provider();
    }

    private void content() {
        if (usage != null) usage.content();
    }
}
