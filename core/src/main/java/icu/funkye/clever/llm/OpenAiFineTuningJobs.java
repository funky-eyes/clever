package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import icu.funkye.clever.persistence.StableKeyHash;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.whole;

/** OpenAI-compatible supervised fine-tuning with team-owned text datasets and private provider handles. */
final class OpenAiFineTuningJobs {
    static final int MAX_INPUT_BYTES = OpenAiJobJsonLines.MAX_INPUT_BYTES;
    private static final Set<String> FIELDS = Set.of(
            "model", "training_file", "validation_file", "seed", "suffix", "metadata", "method", "hyperparameters");
    private static final Set<String> HYPERPARAMETERS = Set.of("n_epochs", "batch_size", "learning_rate_multiplier");
    private static final Set<String> STATUSES =
            Set.of("validating_files", "queued", "running", "pausing", "paused", "succeeded", "failed", "cancelled");
    private static final Set<String> TERMINAL = Set.of("succeeded", "failed", "cancelled");
    private static final Set<String> ROLES = Set.of("system", "user", "assistant");
    private static final Set<String> LEVELS = Set.of("info", "warn", "error");
    private static final Set<String> METRICS = Set.of(
            "step",
            "epoch",
            "train_loss",
            "train_mean_token_accuracy",
            "valid_loss",
            "valid_mean_token_accuracy",
            "full_valid_loss",
            "full_valid_mean_token_accuracy");
    private static final Pattern TRAINED_MODEL = Pattern.compile("[A-Za-z0-9_.:/-]{1,255}");
    private static final String EVENT_PREFIX = "ftevent-";

    private OpenAiFineTuningJobs() {}

    static ObjectNode create(ObjectNode request) {
        if (request == null || !FIELDS.containsAll(request.propertyNames()))
            throw Failure.invalid(null, "Unsupported fine-tuning option.");
        var body = request.deepCopy();
        for (var field : FIELDS) {
            if (body.path(field).isNull()) body.remove(field);
        }
        if (!text(body.path("model"), 128)) throw Failure.invalid("model", "Expected a model alias.");
        for (var field : Set.of("training_file", "validation_file")) {
            if (field.equals("validation_file") && !body.has(field)) continue;
            if (!OpenAiFilesWire.publicId(body.path(field).stringValue(null)))
                throw Failure.invalid(field, "Expected a public file ID.");
        }
        if (body.path("training_file").equals(body.path("validation_file")))
            throw Failure.invalid("validation_file", "Training and validation datasets must be distinct.");
        if (body.has("suffix") && !text(body.get("suffix"), 64))
            throw Failure.invalid("suffix", "Invalid model suffix.");
        if (body.has("seed") && (!whole(body.path("seed")) || !body.path("seed").canConvertToInt()))
            throw Failure.invalid("seed", "Expected a nonnegative 32-bit integer.");
        if (body.has("metadata")) {
            var data = body.get("metadata");
            if (!data.isObject()
                    || data.size() > 16
                    || data.properties().stream()
                            .anyMatch(entry -> entry.getKey().isBlank()
                                    || entry.getKey().length() > 64
                                    || !entry.getValue().isTextual()
                                    || entry.getValue().stringValue(null).length() > 512))
                throw Failure.invalid("metadata", "Invalid fine-tuning metadata.");
        }
        if (body.has("method")) {
            var method = body.get("method");
            if (!method.isObject()
                    || !Set.of("type", "supervised").containsAll(method.propertyNames())
                    || !"supervised".equals(method.path("type").stringValue(null))
                    || body.has("hyperparameters"))
                throw Failure.invalid("method", "Expected one supervised fine-tuning method.");
            if (method.has("supervised")) {
                var config = method.get("supervised");
                if (!config.isObject() || !Set.of("hyperparameters").containsAll(config.propertyNames()))
                    throw Failure.invalid("method", "Invalid supervised fine-tuning configuration.");
                if (config.has("hyperparameters") && !validHyperparameters(config.get("hyperparameters")))
                    throw Failure.invalid("method", "Invalid supervised hyperparameters.");
            }
        }
        if (body.has("hyperparameters") && !validHyperparameters(body.get("hyperparameters")))
            throw Failure.invalid("hyperparameters", "Invalid supervised hyperparameters.");
        return body;
    }

    private static boolean text(JsonNode value, int max) {
        if (!value.isTextual()) return false;
        String s = value.stringValue(null);
        return !s.isBlank() && s.length() <= max && s.chars().noneMatch(Character::isISOControl);
    }

    static void prepareDatedAzure(ObjectNode body) {
        body.remove("metadata");
        var method = body.remove("method");
        if (method != null && method.path("supervised").has("hyperparameters"))
            body.set("hyperparameters", method.path("supervised").get("hyperparameters"));
        if (body.get("hyperparameters") instanceof ObjectNode parameters) {
            for (var name : HYPERPARAMETERS) {
                if ("auto".equals(parameters.path(name).stringValue(null))) parameters.remove(name);
            }
            if (parameters.isEmpty()) body.remove("hyperparameters");
        }
    }

    static void normalizeAzure(ObjectNode body) {
        String status = body.path("status").stringValue(null);
        if ("pending".equals(status)) body.put("status", "queued");
        if (!body.has("seed")) body.putNull("seed");
        if (!body.hasNonNull("result_files") && !"succeeded".equals(status)) body.putArray("result_files");
    }

    private static boolean validHyperparameters(JsonNode params) {
        if (!params.isObject() || !HYPERPARAMETERS.containsAll(params.propertyNames())) return false;
        return params.properties().stream().allMatch(entry -> {
            var n = entry.getValue();
            if ("auto".equals(n.stringValue(null))) return true;
            if ("learning_rate_multiplier".equals(entry.getKey()))
                return n.isNumber() && Double.isFinite(n.doubleValue()) && n.doubleValue() > 0;
            int max = "batch_size".equals(entry.getKey()) ? 256 : 50;
            return whole(n) && n.longValue() >= 1 && n.longValue() <= max;
        });
    }

    static void validateInput(byte[] jsonl) {
        OpenAiJobJsonLines.validate(jsonl, row -> {
            var messages = row.path("messages");
            if (!Set.of("messages").equals(row.propertyNames()) || !messages.isArray() || messages.isEmpty())
                throw invalidDataset();
            for (var msg : messages) {
                String role = msg.path("role").stringValue(null);
                if (role == null
                        || !ROLES.contains(role)
                        || !msg.path("content").isTextual()
                        || msg.path("content").stringValue(null).isBlank()
                        || !Set.of("role", "content", "weight").containsAll(msg.propertyNames()))
                    throw invalidDataset();
                if (msg.has("weight")
                        && (!role.equals("assistant")
                                || !whole(msg.path("weight"))
                                || msg.path("weight").longValue() > 1)) throw invalidDataset();
            }
            if (!"assistant"
                    .equals(messages.get(messages.size() - 1).path("role").stringValue(null))) throw invalidDataset();
        });
    }

    private static Failure invalidDataset() {
        return Failure.invalid(null, "Expected supervised text chat examples ending in an assistant message.");
    }

    static ObjectNode project(
            ObjectNode upstream,
            String publicId,
            String publicModel,
            String expectedProviderModel,
            Map<String, String> upstreamInputs,
            Map<String, String> publicInputs,
            Function<String, String> outputFileId) {
        String status = upstream.path("status").stringValue(null);
        if (!"fine_tuning.job".equals(upstream.path("object").stringValue(null))
                || status == null
                || !STATUSES.contains(status)
                || !expectedProviderModel.equals(upstream.path("model").stringValue(null))
                || !upstreamInputs
                        .get("training_file")
                        .equals(upstream.path("training_file").stringValue(null))
                || !matchesValidation(upstream.path("validation_file"), upstreamInputs.get("validation_file"))
                || !whole(upstream.path("created_at"))) throw Failure.provider();
        OpenAiFilesWire.upstreamId(upstream.path("id").stringValue(null));
        var job = JSON.createObjectNode()
                .put("object", "fine_tuning.job")
                .put("id", publicId)
                .put("model", publicModel)
                .put("status", status)
                .put("created_at", upstream.path("created_at").longValue())
                .put("training_file", publicInputs.get("training_file"))
                .put("validation_file", publicInputs.get("validation_file"));
        var seed = upstream.path("seed");
        if (seed.isNull()) job.putNull("seed");
        else if (whole(seed) && seed.canConvertToInt()) job.put("seed", seed.intValue());
        else throw Failure.provider();
        for (var field : Set.of("trained_tokens", "finished_at", "estimated_finish")) {
            var value = upstream.path(field);
            if (value.isNull() || value.isMissingNode()) job.putNull(field);
            else if (whole(value)) job.put(field, value.longValue());
            else throw Failure.provider();
        }
        if (!job.path("finished_at").isNull()
                && job.path("finished_at").longValue() < job.path("created_at").longValue()) throw Failure.provider();
        var trained = upstream.path("fine_tuned_model");
        if (status.equals("succeeded")) {
            if (!trained.isTextual()
                    || !TRAINED_MODEL.matcher(trained.stringValue(null)).matches()) throw Failure.provider();
            job.put("fine_tuned_model", "ft:" + publicId);
        } else {
            if (!trained.isNull() && !trained.isMissingNode()) throw Failure.provider();
            job.putNull("fine_tuned_model");
        }
        var params = upstream.path("hyperparameters");
        var method = upstream.path("method");
        if (!method.isMissingNode() && !method.isNull()) {
            if (!"supervised".equals(method.path("type").stringValue(null))) throw Failure.provider();
            var projected = job.putObject("method").put("type", "supervised");
            var settings = method.path("supervised").path("hyperparameters");
            if (!settings.isMissingNode()) {
                if (!validHyperparameters(settings)) throw Failure.provider();
                projected.putObject("supervised").set("hyperparameters", settings.deepCopy());
                if (params.isMissingNode()) params = settings;
            }
        }
        if (params.isMissingNode()) job.putObject("hyperparameters");
        else if (validHyperparameters(params)) job.set("hyperparameters", params.deepCopy());
        else throw Failure.provider();
        if (status.equals("failed")) {
            var error = job.putObject("error")
                    .put("code", "fine_tuning_failed")
                    .put("message", "The fine-tuning provider reported failure.");
            var param = upstream.path("error").path("param").stringValue(null);
            if ("validation_file".equals(param) || "training_file".equals(param)) error.put("param", param);
            else error.putNull("param");
        } else job.putNull("error");
        var result = upstream.path("result_files");
        if (!result.isArray() || result.size() > 16) throw Failure.provider();
        var references = new java.util.LinkedHashSet<String>();
        for (var item : result) {
            String id = OpenAiFilesWire.upstreamId(item.stringValue(null));
            if (upstreamInputs.containsValue(id) || !references.add(id)) throw Failure.provider();
        }
        var files = job.putArray("result_files");
        references.forEach(id -> files.add(outputFileId.apply(id)));
        return job;
    }

    private static boolean matchesValidation(JsonNode reply, String expected) {
        return expected == null ? reply.isNull() || reply.isMissingNode() : expected.equals(reply.stringValue(null));
    }

    static boolean terminal(String status) {
        return status != null && TERMINAL.contains(status);
    }

    static ObjectNode events(ObjectNode upstream, String publicJobId, Map<String, String> publicToNative) {
        var rows = upstream.path("data");
        if (!"list".equals(upstream.path("object").stringValue(null))
                || !rows.isArray()
                || rows.size() > 100
                || !upstream.path("has_more").isBoolean()
                || rows.isEmpty() && upstream.path("has_more").booleanValue()) throw Failure.provider();
        var out = JSON.createObjectNode()
                .put("object", "list")
                .put("has_more", upstream.path("has_more").booleanValue());
        var list = out.putArray("data");
        var bindings = new LinkedHashMap<String, String>();
        for (var row : rows) {
            String nativeId = OpenAiFilesWire.upstreamId(row.path("id").stringValue(null));
            String level = row.path("level").stringValue(null);
            if (!"fine_tuning.job.event".equals(row.path("object").stringValue(null))
                    || !whole(row.path("created_at"))
                    || level == null
                    || !LEVELS.contains(level)
                    || !row.path("message").isTextual()) throw Failure.provider();
            String cursor = EVENT_PREFIX + StableKeyHash.composite(publicJobId, nativeId);
            if (bindings.put(cursor, nativeId) != null) throw Failure.provider();
            var event = list.addObject()
                    .put("id", cursor)
                    .put("object", "fine_tuning.job.event")
                    .put("created_at", row.path("created_at").longValue())
                    .put("level", level);
            var type = row.path("type");
            String message = row.path("message").stringValue(null);
            if ("metrics".equals(type.stringValue(null))) {
                event.put("type", "metrics").put("message", "Training metrics updated.");
                var metrics = event.putObject("data");
                var data = row.path("data");
                for (var key : METRICS) {
                    var value = data.path(key);
                    if (value.isNumber() && Double.isFinite(value.doubleValue())) metrics.set(key, value);
                }
            } else {
                if (!type.isNull() && !type.isMissingNode() && !"message".equals(type.stringValue(null)))
                    throw Failure.provider();
                event.put("type", "message").putNull("data");
                event.put(
                        "message",
                        switch (message) {
                            case "Fine tuning job successfully completed",
                                    "Job enqueued. Waiting for jobs ahead to complete.",
                                    "Training started.",
                                    "Job cancelled." -> message;
                            default ->
                                switch (level) {
                                    case "error" -> "The provider reported a fine-tuning error.";
                                    case "warn" -> "The provider reported a fine-tuning warning.";
                                    default -> "The provider reported a fine-tuning update.";
                                };
                        });
            }
        }
        publicToNative.putAll(bindings);
        return out;
    }
}
