package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Function;

/** The batch capability grants the configured provider model for a bounded file of text requests. */
final class OpenAiBatchJobs {
    static final int MAX_INPUT_BYTES = OpenAiJobJsonLines.MAX_INPUT_BYTES;
    static final int MAX_ROWS = OpenAiJobJsonLines.MAX_ROWS;
    private static final String CHAT = "/v1/chat/completions";
    private static final String EMBEDDINGS = "/v1/embeddings";
    private static final String AZURE_DATED_CHAT = "/chat/completions";
    private static final Set<String> CREATE = Set.of("completion_window", "endpoint", "input_file_id", "metadata");
    private static final Set<String> ROW = Set.of("custom_id", "method", "url", "body");
    private static final Set<String> CHAT_FIELDS =
            Set.of("model", "messages", "max_completion_tokens", "max_tokens", "temperature", "top_p", "stream");
    private static final Set<String> MESSAGE_FIELDS = Set.of("role", "content");
    private static final Set<String> ROLES = Set.of("system", "developer", "user", "assistant");
    private static final Set<String> EMBEDDING_FIELDS = Set.of("model", "input", "encoding_format", "dimensions");
    private static final Set<String> STATES = Set.of(
            "validating", "failed", "in_progress", "finalizing", "completed", "expired", "cancelling", "cancelled");
    private static final Set<String> TERMINAL = Set.of("failed", "completed", "expired", "cancelled");
    private static final Set<String> TIMESTAMPS = Set.of(
            "in_progress_at",
            "expires_at",
            "finalizing_at",
            "completed_at",
            "failed_at",
            "expired_at",
            "cancelling_at",
            "cancelled_at");

    private OpenAiBatchJobs() {}

    static ObjectNode create(ObjectNode body) {
        if (body == null || !CREATE.containsAll(body.propertyNames()))
            throw Failure.invalid(null, "Unsupported batch create field.");
        if (!"24h".equals(body.path("completion_window").stringValue(null)))
            throw Failure.invalid("completion_window", "Expected a 24h completion window.");
        var endpoint = body.path("endpoint").stringValue(null);
        if (!CHAT.equals(endpoint) && !EMBEDDINGS.equals(endpoint))
            throw Failure.invalid("endpoint", "Select the chat completions or embeddings endpoint.");
        if (!OpenAiFilesWire.publicId(body.path("input_file_id").stringValue(null)))
            throw Failure.invalid("input_file_id", "Expected a public batch input file ID.");
        var metadata = body.get("metadata");
        if (metadata != null && !metadata.isNull() && !validMetadata(metadata))
            throw Failure.invalid("metadata", "Expected up to 16 string metadata entries.");
        return body.deepCopy();
    }

    private static boolean validMetadata(JsonNode values) {
        if (!values.isObject() || values.size() > 16) return false;
        for (var property : values.properties()) {
            if (property.getKey().isBlank()
                    || property.getKey().length() > 64
                    || !property.getValue().isTextual()
                    || property.getValue().stringValue(null).length() > 512) return false;
        }
        return true;
    }

    static void prepareAzure(ObjectNode body, boolean versionOne) {
        if (!CHAT.equals(body.path("endpoint").stringValue(null)))
            throw Failure.invalid("endpoint", "Azure batch supports the chat completions endpoint.");
        if (!versionOne) body.put("endpoint", AZURE_DATED_CHAT);
    }

    static void normalizeAzure(ObjectNode body) {
        if (AZURE_DATED_CHAT.equals(body.path("endpoint").stringValue(null))) body.put("endpoint", CHAT);
    }

    static void validateInput(byte[] bytes, String endpoint, String providerModel) {
        if (!CHAT.equals(endpoint) && !EMBEDDINGS.equals(endpoint)) throw invalidInput();
        var ids = new HashSet<String>();
        OpenAiJobJsonLines.validate(bytes, row -> {
            if (!ROW.equals(row.propertyNames())
                    || !"POST".equals(row.path("method").stringValue(null))
                    || !endpoint.equals(row.path("url").stringValue(null))) throw invalidInput();
            var id = row.path("custom_id");
            if (!id.isTextual()
                    || id.stringValue(null).isBlank()
                    || id.stringValue(null).length() > 128
                    || !ids.add(id.stringValue(null))) throw invalidInput();
            if (!(row.path("body") instanceof ObjectNode body)
                    || providerModel == null
                    || !providerModel.equals(body.path("model").stringValue(null))) throw invalidInput();
            if (CHAT.equals(endpoint)) validateChat(body);
            else validateEmbeddings(body);
        });
    }

    private static void validateChat(ObjectNode body) {
        var messages = body.path("messages");
        if (!CHAT_FIELDS.containsAll(body.propertyNames())
                || !messages.isArray()
                || messages.isEmpty()
                || (body.has("stream")
                        && (!body.path("stream").isBoolean()
                                || body.path("stream").booleanValue()))) throw invalidInput();
        for (var message : messages) {
            var role = message.path("role");
            if (!message.isObject()
                    || !MESSAGE_FIELDS.equals(message.propertyNames())
                    || !role.isTextual()
                    || !ROLES.contains(role.stringValue(null))
                    || !message.path("content").isTextual()) throw invalidInput();
        }
        if (body.has("max_tokens") && body.has("max_completion_tokens")) throw invalidInput();
        for (var name : Set.of("max_tokens", "max_completion_tokens")) {
            var value = body.get(name);
            if (value != null && (!OpenAiChatJson.whole(value) || !value.canConvertToInt() || value.intValue() == 0))
                throw invalidInput();
        }
        OpenAiChatJson.range(body, "temperature", 0, 2);
        OpenAiChatJson.range(body, "top_p", 0, 1);
    }

    private static void validateEmbeddings(ObjectNode body) {
        if (!EMBEDDING_FIELDS.containsAll(body.propertyNames())) throw invalidInput();
        var input = body.path("input");
        if (!input.isTextual() && !input.isArray()) throw invalidInput();
        if (input.isArray()) {
            for (var item : input) if (!item.isTextual()) throw invalidInput();
        }
        OpenAiEmbeddings.request(OpenAiChatJson.JSON.writeValueAsBytes(body));
    }

    private static Failure invalidInput() {
        return Failure.invalid(
                "input_file_id", "Invalid batch JSONL or a request outside the selected endpoint and model.");
    }

    static boolean terminal(String status) {
        return status != null && TERMINAL.contains(status);
    }

    static ObjectNode project(
            ObjectNode upstream,
            String publicId,
            String publicModel,
            String expectedProviderModel,
            String upstreamInputFileId,
            String publicInputFileId,
            String endpoint,
            Function<String, String> outputFileId) {
        if (upstream == null
                || !"batch".equals(upstream.path("object").stringValue(null))
                || !"24h".equals(upstream.path("completion_window").stringValue(null))
                || !endpoint.equals(upstream.path("endpoint").stringValue(null))
                || !upstreamInputFileId.equals(upstream.path("input_file_id").stringValue(null)))
            throw Failure.provider();
        OpenAiFilesWire.upstreamId(upstream.path("id").stringValue(null));
        var status = upstream.path("status");
        if (!status.isTextual() || !STATES.contains(status.stringValue(null))) throw Failure.provider();
        var result = OpenAiChatJson.JSON
                .createObjectNode()
                .put("object", "batch")
                .put("id", publicId)
                .put("input_file_id", publicInputFileId)
                .put("endpoint", endpoint)
                .put("completion_window", "24h")
                .put("status", status.stringValue(null))
                .put("created_at", count(upstream.path("created_at")));
        if (upstream.hasNonNull("model")) {
            if (!expectedProviderModel.equals(upstream.path("model").stringValue(null))) throw Failure.provider();
            result.put("model", publicModel);
        }
        for (String name : TIMESTAMPS) if (upstream.hasNonNull(name)) result.put(name, count(upstream.path(name)));
        if (upstream.hasNonNull("request_counts")) {
            var counts = upstream.path("request_counts");
            long done = count(counts.path("completed")),
                    failed = count(counts.path("failed")),
                    total = count(counts.path("total"));
            if (total > MAX_ROWS
                    || failed > total
                    || done > total - failed
                    || ("completed".equals(status.stringValue(null)) && done != total - failed))
                throw Failure.provider();
            result.putObject("request_counts")
                    .put("completed", done)
                    .put("failed", failed)
                    .put("total", total);
        }
        if (upstream.hasNonNull("usage")) copyUsage(upstream.path("usage"), result);
        // Metadata is restored by the caller from the authorized create request.
        var output = fileId(upstream, "output_file_id");
        var error = fileId(upstream, "error_file_id");
        if (upstreamInputFileId.equals(output)
                || upstreamInputFileId.equals(error)
                || (output != null && output.equals(error))) throw Failure.provider();
        if (output != null) result.put("output_file_id", outputFileId.apply(output));
        if (error != null) result.put("error_file_id", outputFileId.apply(error));
        return result;
    }

    private static String fileId(ObjectNode upstream, String field) {
        return upstream.hasNonNull(field)
                ? OpenAiFilesWire.upstreamId(upstream.path(field).stringValue(null))
                : null;
    }

    private static long count(JsonNode node) {
        if (!OpenAiChatJson.whole(node)) throw Failure.provider();
        return node.longValue();
    }

    private static void copyUsage(JsonNode source, ObjectNode result) {
        long input = count(source.path("input_tokens")), output = count(source.path("output_tokens"));
        long total = count(source.path("total_tokens"));
        if (total < output || input != total - output) throw Failure.provider();
        var usage = result.putObject("usage")
                .put("input_tokens", input)
                .put("output_tokens", output)
                .put("total_tokens", total);
        copyDetail(source, usage, "input_tokens_details", "cached_tokens", input);
        copyDetail(source, usage, "output_tokens_details", "reasoning_tokens", output);
    }

    private static void copyDetail(JsonNode source, ObjectNode usage, String field, String detail, long max) {
        if (!source.hasNonNull(field)) return;
        long value = count(source.path(field).path(detail));
        if (value > max) throw Failure.provider();
        usage.putObject(field).put(detail, value);
    }

    static LlmUsageStore.Counts usage(ObjectNode projected) {
        var usage = projected.path("usage");
        if (usage.isMissingNode() || usage.isNull()) return null;
        var cached = usage.path("input_tokens_details").path("cached_tokens");
        return new LlmUsageStore.Counts(
                usage.path("input_tokens").longValue(),
                usage.path("output_tokens").longValue(),
                cached.isMissingNode() ? null : cached.longValue(),
                usage.path("total_tokens").longValue());
    }
}
