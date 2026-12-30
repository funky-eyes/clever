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
    // Capture during dispatch. The asynchronous ensemble relay must compare all terminal
    // reports before publishing a combined total, even if a later report restores the first.
    private final boolean ensemble = LlmUsageAttempt.ensemble();
    private final boolean azure;
    private final boolean logprobs;
    private final OpenAiChatAudio.Stream audio;
    private final Choice[] states;
    private String id;
    private long created;
    private int unfinished;
    private boolean sawContent;
    private JsonNode finalUsage;
    private boolean ended;
    private final OpenAiTools.Selection tools;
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
        this(alias, includeUsage, attempt, tools, azure, null, false, 1);
    }

    OpenAiStreamChunks(
            String alias,
            boolean includeUsage,
            LlmUsageAttempt attempt,
            OpenAiTools.Selection tools,
            boolean azure,
            OpenAiChatAudio.Stream audio,
            boolean logprobs,
            int expectedChoices) {
        if (expectedChoices < 1
                || expectedChoices > OpenAiChatJson.MAX_CHOICES
                || expectedChoices > 1 && (audio != null || azure))
            throw new IllegalArgumentException("Unsupported Chat stream choice count");
        this.audio = audio;
        this.tools = tools;
        this.attempt = attempt;
        this.alias = alias;
        this.includeUsage = includeUsage;
        this.azure = azure;
        this.logprobs = logprobs;
        states = new Choice[expectedChoices];
        Arrays.setAll(states, index -> new Choice());
        unfinished = expectedChoices;
    }

    @Override
    public LlmUsageStore.Counts counts() {
        return counts;
    }

    @Override
    public byte[] project(byte[] data) {
        if (ended) throw OpenAiApi.Failure.provider();
        byte[] frame;
        if (done(data)) {
            ended = true;
            frame = finalUsage == null ? DONE : usageFrame();
        } else if (includeUsage && !ensemble && !azure && audio == null && !legacy()) {
            // On ordinary Chat SSE, wait for the provider marker before publishing one aggregate.
            // Retain only the projected counts. A cancellation cannot suppress settlement.
            var chunk = transform(OpenAiChatJson.eventObject(data));
            var reading = chunk.remove("usage");
            if (counts != null) finalUsage = reading;
            frame = chunk.path("choices").isEmpty() ? null : frame(OpenAiChatJson.JSON.writeValueAsBytes(chunk));
        } else {
            frame = project(OpenAiChatJson.eventObject(data));
        }
        if (audio != null && frame != null) audio.frame(frame.length);
        return frame;
    }

    boolean donePending() {
        return ended && finalUsage != null;
    }

    private byte[] usageFrame() {
        var chunk = header();
        chunk.putArray("choices");
        chunk.set("usage", finalUsage);
        return frame(OpenAiChatJson.JSON.writeValueAsBytes(chunk));
    }

    boolean done(byte[] data) {
        if (!Arrays.equals(data, MARKER)) return false;
        if (unfinished != 0) throw OpenAiApi.Failure.provider();
        return true;
    }

    /** Whether this completion projects onto the legacy single-call {@code function_call} wire shape. */
    boolean legacy() {
        return tools.legacy();
    }

    byte[] project(ObjectNode src) {
        var result = transform(src);
        return result == null ? null : frame(OpenAiChatJson.JSON.writeValueAsBytes(result));
    }

    private ObjectNode header() {
        return OpenAiChatJson.JSON
                .createObjectNode()
                .put("id", id)
                .put("object", "chat.completion.chunk")
                .put("created", created)
                .put("model", alias);
    }

    ObjectNode transform(ObjectNode src) {
        if (src == null || src.hasNonNull("error")) throw OpenAiApi.Failure.provider();
        if (azure && !src.has("error") && OpenAiTools.absent(src.path("usage"))) {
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
        if (!OpenAiChatJson.textEquals(src.path("object"), "chat.completion.chunk")
                || !OpenAiChatJson.nonempty(src.path("id"))
                || !OpenAiChatJson.whole(src.path("created"))
                || !OpenAiChatJson.nonempty(src.path("model"))
                || !src.path("choices").isArray()) throw OpenAiApi.Failure.provider();
        String chunkId = src.get("id").textValue();
        if (id != null && !id.equals(chunkId)) throw OpenAiApi.Failure.provider();
        id = chunkId;
        created = src.get("created").longValue();
        var result = header();
        var output = result.putArray("choices");
        var choices = src.get("choices");
        var usage = src.get("usage");
        boolean hasUsage = usage != null && !usage.isNull();
        if (choices.size() > states.length || choices.isEmpty() && (unfinished != 0 || !hasUsage))
            throw OpenAiApi.Failure.provider();
        int seen = 0;
        for (var choice : choices) {
            var index = choice.path("index");
            if (!OpenAiChatJson.whole(index) || index.longValue() >= states.length) throw OpenAiApi.Failure.provider();
            int position = index.intValue();
            int bit = 1 << position;
            if (states[position].finished || (seen & bit) != 0) throw OpenAiApi.Failure.provider();
            seen |= bit;
            projectChoice(choice, output.addObject().put("index", position), states[position]);
        }
        if (hasUsage) {
            // A legacy call, like a multi-choice call, settles on one terminal aggregate: usage arriving while
            // choices are unfinished, or after counts were already reported, is ambiguous and must be
            // rejected even when usage is not forwarded.
            if ((states.length > 1 || legacy()) && (unfinished != 0 || counts != null))
                throw OpenAiApi.Failure.provider();
            OpenAiChatJson.copyUsage(usage, result, audio != null);
            if (unfinished == 0) {
                var reported = OpenAiChatJson.reported(result.get("usage"));
                if (states.length > 1 || legacy()) OpenAiChatJson.checkChoiceTotal(reported);
                counts = reported;
            }
            if (!includeUsage) {
                if (choices.isEmpty()) return null;
                result.remove("usage");
            }
        } else if (includeUsage && usage != null) result.putNull("usage");
        if (attempt != null) {
            for (var item : output) {
                var delta = item.path("delta");
                attempt.observedChat(delta);
                if (!sawContent && OpenAiChatJson.hasContent(delta)) {
                    sawContent = true;
                    attempt.content();
                }
            }
        }
        return result;
    }

    private void projectChoice(JsonNode choice, ObjectNode item, Choice state) {
        var delta = choice.path("delta");
        if (!delta.isObject()) throw OpenAiApi.Failure.provider();
        var legacy = delta.path("function_call");
        var hasLegacy = !OpenAiTools.absent(legacy);
        if (hasLegacy) {
            if (!tools.legacy()) throw OpenAiApi.Failure.provider();
            if (!OpenAiTools.absent(delta.path("tool_calls"))) throw OpenAiApi.Failure.provider();
            if (state.toolCalls != null) throw OpenAiApi.Failure.provider();
            if (state.legacy == null) state.legacy = new OpenAiTools.LegacyStream(tools);
            state.legacy.accept(legacy);
        } else if (!OpenAiTools.absent(delta.path("tool_calls"))) {
            if (tools.legacy() || state.legacy != null) throw OpenAiApi.Failure.provider();
        }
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
            if (state.toolCalls == null) state.toolCalls = new OpenAiTools.Stream(tools);
            target.set("tool_calls", state.toolCalls.accept(calls));
        }
        var finish = choice.get("finish_reason");
        if (finish == null || finish.isNull()) {
            item.putNull("finish_reason");
            return;
        }
        if (!finish.isTextual() || !OpenAiChatJson.FINISH.contains(finish.textValue()))
            throw OpenAiApi.Failure.provider();
        if ("stop".equals(finish.textValue()) && state.toolCalls != null && state.toolCalls.inferredIndices())
            finish = OpenAiChatJson.JSON.getNodeFactory().stringNode("tool_calls");
        if ("tool_calls".equals(finish.textValue()) && (state.toolCalls == null || !state.toolCalls.complete())
                || "stop".equals(finish.textValue()) && (state.toolCalls != null || state.legacy != null))
            throw OpenAiApi.Failure.provider();
        // A legacy call is emitted only as one validated object on function_call finish; never a partial fragment.
        if ("function_call".equals(finish.textValue()) != (state.legacy != null)) throw OpenAiApi.Failure.provider();
        if (state.legacy != null) target.set("function_call", state.legacy.complete());
        if (audio != null) audio.finish(finish);
        item.set("finish_reason", finish);
        state.toolCalls = null;
        state.legacy = null;
        state.finished = true;
        unfinished--;
    }

    private static final class Choice {
        private boolean finished;
        private OpenAiTools.Stream toolCalls;
        private OpenAiTools.LegacyStream legacy;
    }

    private static final List<String> DELTA_TEXT = List.of("content", "refusal");

    static byte[] frame(byte[] json) {
        byte[] frame = Arrays.copyOf(PREFIX, PREFIX.length + json.length + 2);
        System.arraycopy(json, 0, frame, PREFIX.length, json.length);
        frame[frame.length - 2] = frame[frame.length - 1] = '\n';
        return frame;
    }
}
