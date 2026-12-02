package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.StableKeyHash;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static icu.funkye.clever.llm.OpenAiApi.Failure;

/** Resolve only tenant-owned inputs and import only output handles returned by the bound job. */
final class OpenAiJobFiles {
    private final LlmFileStore files;
    private final OpenAiJobExchange exchange;
    private final LlmRegistry.Route target;

    OpenAiJobFiles(LlmFileStore files, OpenAiJobExchange exchange, LlmRegistry.Route target) {
        this.files = files;
        this.exchange = exchange;
        this.target = target;
    }

    Map<String, LlmJobStore.Input> resolveInputs(ObjectNode request) throws Exception {
        boolean batch = target.capability() == LlmRegistry.Capability.BATCH;
        var fields = batch ? List.of("input_file_id") : List.of("training_file", "validation_file");
        var bindings = new LinkedHashMap<String, LlmJobStore.Input>();
        for (String field : fields) {
            if (!request.hasNonNull(field)) continue;
            var entry = current(request.get(field).stringValue(null), batch ? "batch" : "fine-tune");
            var input = new LlmJobStore.Input(entry.id(), entry.upstreamId(), entry.alias(), entry.modelId());
            var route = fileRoute(input);
            var content = exchange.input(
                    route,
                    entry,
                    batch ? OpenAiBatchJobs.MAX_INPUT_BYTES : OpenAiFineTuningJobs.MAX_INPUT_BYTES,
                    () -> recheckInput(input));
            if (batch)
                OpenAiBatchJobs.validateInput(
                        content, request.get("endpoint").stringValue(null), target.providerModel());
            else OpenAiFineTuningJobs.validateInput(content);
            bindings.put(field, input);
        }
        return Map.copyOf(bindings);
    }

    void recheckInputs(Map<String, LlmJobStore.Input> inputs) throws Exception {
        for (var input : inputs.values()) recheckInput(input);
    }

    private void recheckInput(LlmJobStore.Input input) throws Exception {
        var file =
                current(input.publicId(), target.capability() == LlmRegistry.Capability.BATCH ? "batch" : "fine-tune");
        if (!file.upstreamId().equals(input.upstreamId()) || !file.modelId().equals(input.modelId()))
            throw OpenAiFiles.notFound();
        fileRoute(input);
    }

    private LlmFileStore.Entry current(String id, String purpose) throws Exception {
        var file = files.find(exchange.team, id).orElseThrow(OpenAiFiles::notFound);
        if (!purpose.equals(file.purpose())
                || (file.expiresAt() != null
                        && file.expiresAt() <= Instant.now().getEpochSecond())) throw OpenAiFiles.notFound();
        if (!file.providerId().equals(target.providerId()) || file.providerVersion() != target.providerVersion())
            throw OpenAiJobs.changed();
        return file;
    }

    LlmRegistry.Route fileRoute(LlmJobStore.Input input) throws Exception {
        var route = exchange.primary(input.alias(), LlmRegistry.Capability.FILES);
        if (route == null
                || !route.modelId().equals(input.modelId())
                || !target.adapter().equals(route.adapter())
                || !target.providerId().equals(route.providerId())
                || target.providerVersion() != route.providerVersion()) throw OpenAiJobs.changed();
        return route;
    }

    static String generatedId(String job, String nativeId) {
        OpenAiFilesWire.upstreamId(nativeId);
        return "file-" + StableKeyHash.composite(job, nativeId).substring(0, 32);
    }

    List<LlmFileStore.Entry> outputs(
            String jobId,
            LlmJobStore jobs,
            Map<String, String> ids,
            LlmJobStore.Input anchor,
            ObjectNode projected,
            LlmCallerStore.Recheck ownership)
            throws Exception {
        if (ids.isEmpty()) return List.of();
        if (ids.size() > 16) throw Failure.provider();
        var route = fileRoute(anchor);
        var result = new ArrayList<LlmFileStore.Entry>();
        var purpose = target.capability() == LlmRegistry.Capability.BATCH ? "batch_output" : "fine-tune-results";
        for (var id : ids.entrySet()) {
            // A previously bound artifact may have been deleted during an earlier polling cycle.
            if (jobs.knowsOutput(exchange.team, jobId, id.getValue(), id.getKey())) continue;
            var obj = exchange.outputMetadata(route, id.getKey(), ownership);
            if (obj == null) {
                // The provider's retention period can expire before the first observation of a finished job.
                for (var field : List.of("output_file_id", "error_file_id"))
                    if (id.getValue().equals(projected.path(field).stringValue(null))) projected.putNull(field);
                if (projected.path("result_files") instanceof tools.jackson.databind.node.ArrayNode results)
                    for (int index = results.size() - 1; index >= 0; index--)
                        if (id.getValue().equals(results.get(index).stringValue(null))) results.remove(index);
                continue;
            }
            String name = obj.path("filename").stringValue(null);
            var bytes = obj.path("bytes");
            if (!"file".equals(obj.path("object").stringValue(null))
                    || !purpose.equals(obj.path("purpose").stringValue(null))
                    || !id.getKey().equals(obj.path("id").stringValue(null))
                    || name == null
                    || name.isBlank()
                    || name.length() > 255
                    || name.contains("/")
                    || name.contains("\\")
                    || name.chars().anyMatch(c -> c < 32 || c == 127)
                    || !bytes.isIntegralNumber()
                    || !bytes.canConvertToLong()
                    || bytes.longValue() < 0) throw Failure.provider();
            var meta = OpenAiFilesWire.metadata(
                    obj, name, purpose, bytes.longValue(), AzureOpenAi.ADAPTER.equals(route.adapter()));
            if (!meta.upstreamId().equals(id.getKey())) throw Failure.provider();
            result.add(new LlmFileStore.Entry(
                    id.getValue(),
                    exchange.team,
                    anchor.alias(),
                    anchor.modelId(),
                    route.providerId(),
                    route.providerVersion(),
                    meta.upstreamId(),
                    name,
                    purpose,
                    bytes.longValue(),
                    meta.createdAt(),
                    meta.status(),
                    meta.expiresAt()));
        }
        return List.copyOf(result);
    }
}
