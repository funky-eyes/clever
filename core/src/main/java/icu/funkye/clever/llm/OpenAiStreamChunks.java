package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/** State for one completion, including usage the caller chose to omit from its stream. */
final class OpenAiStreamChunks implements OpenAiStreams.CompletionChunks {
    private static final byte[] MARKER = "[DONE]".getBytes(StandardCharsets.US_ASCII);
    static final byte[] DONE = "data: [DONE]\n\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PREFIX = "data: ".getBytes(StandardCharsets.US_ASCII);
    private final String alias;
    private final boolean includeUsage;
    private final boolean azure;
    private final boolean logprobs;
    private final OpenAiChatAudio.Stream audio;
    private String id;
    private long created;
    private boolean finished;
    private boolean sawContent;
    private final OpenAiTools.Selection tools;
    private OpenAiTools.Stream toolCalls;
    private final LlmUsageAttempt attempt;
    volatile LlmUsageStore.Counts counts;

    OpenAiStreamChunks(String alias, boolean includeUsage) {
        this(alias, includeUsage, null, OpenAiTools.Selection.NONE);
    }

    OpenAiStreamChunks(String alias, boolean includeUsage, LlmUsageAttempt attempt, OpenAiTools.Selection tools) {
        this(alias, includeUsage, attempt, tools, false);
    }

    OpenAiStreamChunks(
            String alias, boolean includeUsage, LlmUsageAttempt attempt, OpenAiTools.Selection tools, boolean azure) {
        this(alias, includeUsage, attempt, tools, azure, null, false);
    }

    OpenAiStreamChunks(
            String alias,
            boolean includeUsage,
            LlmUsageAttempt attempt,
            OpenAiTools.Selection tools,
            boolean azure,
            OpenAiChatAudio.Stream audio,
            boolean logprobs) {
        this.audio = audio;
        this.tools = tools;
        this.attempt = attempt;
        this.alias = alias;
        this.includeUsage = includeUsage;
        this.azure = azure;
        this.logprobs = logprobs;
    }

    @Override
    public LlmUsageStore.Counts counts() {
        return counts;
    }

    @Override
    public byte[] project(byte[] data) {
        byte[] frame = done(data) ? DONE : project(OpenAiChatJson.object(data));
        if (audio != null && frame != null) audio.frame(frame.length);
        return frame;
    }

    boolean done(byte[] data) {
        if (!Arrays.equals(data, MARKER)) return false;
        if (!finished) throw OpenAiApi.Failure.provider();
        return true;
    }

    byte[] project(ObjectNode src) {
        var result = transform(src);
        return result == null ? null : frame(OpenAiChatJson.JSON.writeValueAsBytes(result));
    }

    ObjectNode transform(ObjectNode src) {
        if (azure && src != null && !src.has("error") && OpenAiTools.absent(src.path("usage"))) {
            var choices = src.path("choices");
            if (id == null
                    && choices.isArray()
                    && choices.isEmpty()
                    && (src.path("prompt_filter_results").isArray()
                            || src.path("prompt_annotations").isArray())) return null;
            if (id != null && choices.isArray() && choices.size() == 1) {
                var choice = choices.get(0);
                if (OpenAiTools.absent(choice.path("delta"))
                        && choice.path("content_filter_offsets").isObject()
                        && choice.path("content_filter_results").isObject()
                        && OpenAiChatJson.whole(choice.path("index"))
                        && choice.get("index").longValue() == 0) {
                    var finish = choice.path("finish_reason");
                    if (OpenAiTools.absent(finish)) {
                        for (var category : choice.path("content_filter_results"))
                            if (category.path("filtered").asBoolean(false)) throw OpenAiApi.Failure.provider();
                        return null;
                    }
                    if (OpenAiChatJson.textEquals(finish, "content_filter")) {
                        src = OpenAiChatJson.JSON
                                .createObjectNode()
                                .put("id", id)
                                .put("model", alias)
                                .put("object", "chat.completion.chunk")
                                .put("created", created);
                        src.putArray("choices")
                                .addObject()
                                .put("index", 0)
                                .put("finish_reason", "content_filter")
                                .putObject("delta");
                    }
                }
            }
        }
        if (src == null
                || !OpenAiChatJson.textEquals(src.path("object"), "chat.completion.chunk")
                || !OpenAiChatJson.nonempty(src.path("id"))
                || !OpenAiChatJson.whole(src.path("created"))
                || !OpenAiChatJson.nonempty(src.path("model"))
                || !src.path("choices").isArray()) throw OpenAiApi.Failure.provider();
        String chunkId = src.get("id").textValue();
        if (id != null && !id.equals(chunkId)) throw OpenAiApi.Failure.provider();
        id = chunkId;
        created = src.get("created").longValue();
        var result = OpenAiChatJson.JSON
                .createObjectNode()
                .put("id", id)
                .put("object", "chat.completion.chunk")
                .put("created", created)
                .put("model", alias);
        var output = result.putArray("choices");
        var choices = src.get("choices");
        var usage = src.get("usage");
        boolean hasUsage = usage != null && !usage.isNull();
        if (choices.isEmpty()) {
            if (!finished || !hasUsage) throw OpenAiApi.Failure.provider();
        } else {
            if (finished || choices.size() != 1) throw OpenAiApi.Failure.provider();
            var choice = choices.get(0);
            var delta = choice.path("delta");
            if (!OpenAiChatJson.whole(choice.path("index"))
                    || choice.get("index").longValue() != 0
                    || !delta.isObject()
                    || delta.has("function_call")) throw OpenAiApi.Failure.provider();
            var item = output.addObject().put("index", 0);
            if (logprobs) OpenAiChatLogprobs.copy(choice, item);
            var target = item.putObject("delta");
            var role = delta.get("role");
            if (role != null && !role.isNull()) {
                if (!OpenAiChatJson.textEquals(role, "assistant")) throw OpenAiApi.Failure.provider();
                target.set("role", role);
            }
            for (String key : DELTA_TEXT) {
                JsonNode value = delta.get(key);
                if (value == null) continue;
                if (!value.isNull() && !value.isTextual()) throw OpenAiApi.Failure.provider();
                target.set(key, value);
            }
            if (audio != null) audio.accept(delta, target);
            var reasoning = OpenAiChatJson.reasoningText(delta);
            if (reasoning != null) target.set("reasoning_content", reasoning);
            var calls = delta.path("tool_calls");
            if (!OpenAiTools.absent(calls)) {
                if (toolCalls == null) toolCalls = new OpenAiTools.Stream(tools);
                toolCalls.accept(calls);
                target.set("tool_calls", calls);
            }
            var finish = choice.get("finish_reason");
            if (finish == null || finish.isNull()) item.putNull("finish_reason");
            else {
                if (!finish.isTextual() || !OpenAiChatJson.FINISH.contains(finish.textValue()))
                    throw OpenAiApi.Failure.provider();
                if ("tool_calls".equals(finish.textValue()) && (toolCalls == null || !toolCalls.complete())
                        || "stop".equals(finish.textValue()) && toolCalls != null) throw OpenAiApi.Failure.provider();
                if (audio != null) audio.finish(finish);
                item.set("finish_reason", finish);
                toolCalls = null;
                finished = true;
            }
        }
        if (hasUsage) {
            OpenAiChatJson.copyUsage(usage, result, audio != null);
            if (finished) counts = OpenAiChatJson.reported(result.get("usage"));
            if (!includeUsage) {
                if (choices.isEmpty()) return null;
                result.remove("usage");
            }
        } else if (includeUsage && usage != null) result.putNull("usage");
        if (attempt != null && !output.isEmpty()) {
            var delta = output.get(0).path("delta");
            attempt.observedChat(delta);
            if (!sawContent && OpenAiChatJson.hasContent(delta)) {
                sawContent = true;
                attempt.content();
            }
        }
        return result;
    }

    private static final List<String> DELTA_TEXT = List.of("content", "refusal");

    static byte[] frame(byte[] json) {
        byte[] frame = Arrays.copyOf(PREFIX, PREFIX.length + json.length + 2);
        System.arraycopy(json, 0, frame, PREFIX.length, json.length);
        frame[frame.length - 2] = frame[frame.length - 1] = '\n';
        return frame;
    }
}
