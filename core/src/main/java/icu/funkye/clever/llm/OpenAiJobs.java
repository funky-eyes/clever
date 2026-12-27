package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.JsonContentType;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import static icu.funkye.clever.llm.OpenAiApi.Failure;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** OpenAI asynchronous jobs remain attached to their original team, model, provider and file grants. */
final class OpenAiJobs {
    private final LlmCallerAccess callers;
    private final LlmFileStore files;
    private final LlmJobStore store;
    private final LlmRegistry.Capability capability;
    private final ApacheLlmTransport http;
    private final AzureOpenAi azure;
    private final Duration timeout;
    private final int maxRequest;
    private final int maxResponse;
    private final int pageOverhead;
    private final int maxSnapshotBytes;

    OpenAiJobs(
            LlmCallerAccess callers,
            LlmFileStore files,
            LlmJobStore store,
            LlmRegistry.Capability capability,
            ApacheLlmTransport http,
            AzureOpenAi azure,
            Duration timeout,
            int maxRequest,
            int maxResponse) {
        this.callers = callers;
        this.files = files;
        this.store = store;
        this.capability = capability;
        this.http = http;
        this.azure = azure;
        this.timeout = timeout;
        this.maxRequest = maxRequest;
        this.maxResponse = maxResponse;
        var page = JSON.createObjectNode().put("object", "list").put("has_more", false);
        String cursor = prefix() + "0".repeat(32);
        page.put("first_id", cursor).put("last_id", cursor).putArray("data");
        pageOverhead = JSON.writeValueAsBytes(page).length;
        maxSnapshotBytes = Math.min(60 * 1024, maxResponse - pageOverhead);
    }

    private boolean batch() {
        return capability == LlmRegistry.Capability.BATCH;
    }

    String path() {
        return batch() ? "batches" : "fine_tuning/jobs";
    }

    private String prefix() {
        return batch() ? "batch_" : "ftjob-";
    }

    private OpenAiJobExchange exchange(GatewayRequest request) throws Exception {
        return new OpenAiJobExchange(callers, http, azure, request, timeout, maxResponse);
    }

    GatewayResponse create(GatewayRequest request, LlmChatGuardrails guardrails) throws Exception {
        var ex = exchange(request);
        noQuery(request);
        var parsed = readObject(request);
        var body = batch() ? OpenAiBatchJobs.create(parsed) : OpenAiFineTuningJobs.create(parsed);
        if (body.hasNonNull("metadata") && JSON.writeValueAsBytes(body.get("metadata")).length >= maxSnapshotBytes)
            throw Failure.invalid("metadata", "Job metadata exceeds the configured response limit.");
        var headers = request.headerValues("x-clever-model");
        if (headers.size() > 1 || (!batch() && !headers.isEmpty()))
            throw Failure.invalid("model", "Use the supported model selector for this job.");
        String alias = batch()
                ? (headers.isEmpty() ? null : headers.getFirst())
                : body.path("model").stringValue(null);
        var target = ex.select(alias, capability);
        var surface = batch() ? LlmGuardrailBindings.Surface.BATCHES : LlmGuardrailBindings.Surface.FINE_TUNING;
        new LlmProtocolGuardrails(
                        guardrails,
                        guardrails.modelScope(surface, ex.caller, target, null),
                        surface,
                        ex.deadline,
                        request.requestAborted(),
                        () -> callers.recheck(ex.caller, target))
                .input(body);
        ObjectNode outgoing = body.deepCopy();
        if (AzureOpenAi.ADAPTER.equals(target.adapter())) {
            boolean versionOne = "v1".equals(AzureOpenAi.version(URI.create(target.baseUrl())));
            if (batch()) OpenAiBatchJobs.prepareAzure(outgoing, versionOne);
            else if (!versionOne) OpenAiFineTuningJobs.prepareDatedAzure(outgoing);
        }
        var jobFiles = new OpenAiJobFiles(files, ex, target);
        var inputs = jobFiles.resolveInputs(body);
        inputs.forEach((field, input) -> outgoing.put(field, input.upstreamId()));
        if (!batch()) outgoing.put("model", target.providerModel());
        if (JSON.writeValueAsBytes(outgoing).length > maxRequest) throw Failure.tooLarge();
        String publicId = prefix() + UUID.randomUUID().toString().replace("-", "");
        // Creation and cancellation are dispatched once, with no failover or transport replay.
        LlmCallerStore.Recheck ownership = () -> jobFiles.recheckInputs(inputs);
        try (var ticket = reserve()) {
            var remote = ex.json(target, "POST", path(), outgoing, ownership);
            String nativeId = OpenAiFilesWire.upstreamId(remote.path("id").stringValue(null));
            var observation = project(jobFiles, publicId, target, inputs, remote, body, ownership);
            var entry = new LlmJobStore.Entry(
                    publicId,
                    capability.wireName(),
                    ex.team,
                    ex.caller.credentialId(),
                    target.alias(),
                    target.modelId(),
                    target.providerId(),
                    target.providerVersion(),
                    target.providerModel(),
                    nativeId,
                    inputs,
                    observation.body.path("created_at").longValue(),
                    0,
                    observation.snapshot);
            if (store instanceof LlmLocalJobStore local) local.insert(entry, observation.outputs, ticket);
            else store.insert(entry, observation.outputs);
            return result(observation.body);
        }
    }

    private LlmResourceWriteQueue.Reservation reserve() {
        if (!(store instanceof LlmLocalJobStore local)) return null;
        var ticket = local.reserve();
        if (ticket == null)
            throw new Failure(
                    503,
                    "server_error",
                    "resource_storage_unavailable",
                    null,
                    "Job storage is temporarily unavailable.");
        return ticket;
    }

    GatewayResponse get(GatewayRequest request) throws Exception {
        return existing(request, false, false);
    }

    GatewayResponse cancel(GatewayRequest request) throws Exception {
        return existing(request, true, false);
    }

    GatewayResponse events(GatewayRequest request) throws Exception {
        return existing(request, false, true);
    }

    private GatewayResponse existing(GatewayRequest request, boolean cancel, boolean events) throws Exception {
        var ex = exchange(request);
        if (request.body().length != 0 && !(cancel && readObject(request).isEmpty()))
            throw Failure.invalid(null, "Unexpected request body.");
        if (!events) noQuery(request);
        String id = request.pathParam("id");
        if (!validId(id)) throw notFound();
        var entry = store.findBound(ex.team, capability.wireName(), id).orElseThrow(OpenAiJobs::notFound);
        var route = ex.primary(entry.alias(), capability);
        if (route == null
                || !entry.modelId().equals(route.modelId())
                || !entry.providerId().equals(route.providerId())
                || entry.providerVersion() != route.providerVersion()
                || !entry.providerModel().equals(route.providerModel())) throw changed();
        var jobFiles = new OpenAiJobFiles(files, ex, route);
        for (var input : entry.inputs().values()) jobFiles.fileRoute(input);
        entry = store.find(ex.team, ex.caller.credentialId(), capability.wireName(), id)
                .orElseThrow(OpenAiJobs::notFound);
        LlmCallerStore.Recheck ownership =
                () -> store.find(ex.team, ex.caller.credentialId(), capability.wireName(), id)
                        .orElseThrow(OpenAiJobs::notFound);
        String boundPath = path() + "/" + OpenAiFilesWire.upstreamId(entry.upstreamId());
        if (events) {
            var page = pagination(request);
            String after = null;
            if (page.after() != null) {
                if (!page.after().matches("ftevent-[a-f0-9]{64}"))
                    throw Failure.invalid("after", "Invalid event cursor.");
                after = store.eventCursor(ex.team, id, page.after())
                        .orElseThrow(() -> Failure.invalid("after", "Unknown event cursor."));
            }
            String path = boundPath + "/events?limit=" + page.limit()
                    + (after == null ? "" : "&after=" + OpenAiFilesWire.upstreamId(after));
            try (var ticket = reserve()) {
                var remote = ex.json(route, "GET", path, null, ownership);
                if (!remote.path("data").isArray() || remote.path("data").size() > page.limit())
                    throw Failure.provider();
                for (var event : remote.path("data")) {
                    if (after != null && after.equals(event.path("id").stringValue(null))) throw Failure.provider();
                }
                var cursors = new LinkedHashMap<String, String>();
                var publicEvents = OpenAiFineTuningJobs.events(remote, id, cursors);
                var response = result(publicEvents);
                if (store instanceof LlmLocalJobStore local) local.rememberEvents(ex.team, id, cursors, ticket);
                else store.rememberEvents(ex.team, id, cursors);
                return response;
            }
        }
        ObjectNode prior = snapshot(entry);
        if (entry.snapshot().terminal()) return result(prior);
        try (var ticket = reserve()) {
            var remote =
                    ex.json(route, cancel ? "POST" : "GET", boundPath + (cancel ? "/cancel" : ""), null, ownership);
            if (!entry.upstreamId().equals(remote.path("id").stringValue(null))
                    || !remote.path("created_at").isIntegralNumber()
                    || remote.path("created_at").longValue() != entry.createdAt()) throw Failure.provider();
            var observation = project(jobFiles, id, route, entry.inputs(), remote, prior, ownership);
            var winner = store instanceof LlmLocalJobStore local
                    ? local.update(entry, observation.snapshot, observation.outputs, ticket)
                    : store.update(entry, observation.snapshot, observation.outputs);
            return result(snapshot(winner));
        }
    }

    private record Observation(ObjectNode body, LlmJobStore.Snapshot snapshot, List<LlmFileStore.Entry> outputs) {}

    private Observation project(
            OpenAiJobFiles jobFiles,
            String id,
            LlmRegistry.Route route,
            Map<String, LlmJobStore.Input> inputs,
            ObjectNode remote,
            ObjectNode original,
            LlmCallerStore.Recheck ownership)
            throws Exception {
        Map<String, String> generated = new LinkedHashMap<>();
        Function<String, String> output =
                key -> generated.computeIfAbsent(key, value -> OpenAiJobFiles.generatedId(id, value));
        var primary = inputs.get(batch() ? "input_file_id" : "training_file");
        if (AzureOpenAi.ADAPTER.equals(route.adapter())) {
            if (batch()) OpenAiBatchJobs.normalizeAzure(remote);
            else OpenAiFineTuningJobs.normalizeAzure(remote);
        }
        ObjectNode projected;
        if (batch()) {
            projected = OpenAiBatchJobs.project(
                    remote,
                    id,
                    route.alias(),
                    route.providerModel(),
                    primary.upstreamId(),
                    primary.publicId(),
                    original.path("endpoint").stringValue(null),
                    output);
        } else {
            Map<String, String> nativeIds = new LinkedHashMap<>(), publicIds = new LinkedHashMap<>();
            inputs.forEach((field, input) -> {
                nativeIds.put(field, input.upstreamId());
                publicIds.put(field, input.publicId());
            });
            projected = OpenAiFineTuningJobs.project(
                    remote, id, route.alias(), route.providerModel(), nativeIds, publicIds, output);
            projected.put("organization_id", route.teamId());
        }
        if (original.hasNonNull("metadata")) projected.set("metadata", original.get("metadata"));
        else projected.putNull("metadata");
        String status = projected.path("status").stringValue(null);
        boolean terminal = batch() ? OpenAiBatchJobs.terminal(status) : OpenAiFineTuningJobs.terminal(status);
        var counts = terminal && batch() ? OpenAiBatchJobs.usage(projected) : null;
        Long trained = terminal && !batch() && projected.hasNonNull("trained_tokens")
                ? projected.get("trained_tokens").longValue()
                : null;
        String trainedModel = !batch() && "succeeded".equals(status)
                ? remote.path("fine_tuned_model").stringValue(null)
                : null;
        if (JSON.writeValueAsBytes(projected).length > maxSnapshotBytes) throw Failure.provider();
        var outputs = jobFiles.outputs(id, store, generated, primary, projected, ownership);
        var state = new LlmJobStore.Snapshot(
                projected.toString(),
                status,
                terminal,
                counts == null ? null : counts.input(),
                counts == null ? null : counts.output(),
                trained,
                trainedModel);
        return new Observation(projected, state, outputs);
    }

    GatewayResponse list(GatewayRequest request) throws Exception {
        var ex = exchange(request);
        if (request.body().length != 0) throw Failure.invalid(null, "Unexpected request body.");
        var query = pagination(request);
        if (query.after() != null && !validId(query.after())) throw Failure.invalid("after", "Invalid job cursor.");
        LlmJobStore.Page page;
        try {
            page = store.list(ex.team, ex.caller.credentialId(), capability.wireName(), query.after(), query.limit());
        } catch (NoSuchElementException invalid) {
            throw Failure.invalid("after", "Unknown job cursor.");
        }
        var body = JSON.createObjectNode().put("object", "list").put("has_more", page.hasMore());
        body.putNull("first_id").putNull("last_id");
        var data = body.putArray("data");
        // Reserve space for both public cursors before sizing the serialized entries.
        int size = pageOverhead;
        for (var entry : page.data()) {
            ObjectNode item = snapshot(entry);
            size += JSON.writeValueAsBytes(item).length + (data.isEmpty() ? 0 : 1);
            if (size > maxResponse) {
                if (data.isEmpty()) throw Failure.provider();
                body.put("has_more", true);
                break;
            }
            if (data.isEmpty()) body.put("first_id", entry.id());
            data.add(item);
            body.put("last_id", entry.id());
        }
        return result(body);
    }

    private static ObjectNode snapshot(LlmJobStore.Entry entry) {
        var node = JSON.readTree(entry.snapshot().json());
        if (!(node instanceof ObjectNode object)) throw Failure.provider();
        return object;
    }

    private GatewayResponse result(ObjectNode value) {
        var response = OpenAiApi.json(200, value);
        if (response.body().length > maxResponse) throw Failure.provider();
        return response;
    }

    private boolean validId(String id) {
        return id != null
                && id.startsWith(prefix())
                && id.length() == prefix().length() + 32
                && id.substring(prefix().length()).chars().allMatch(c -> c >= '0' && c <= '9' || c >= 'a' && c <= 'f');
    }

    private record PageQuery(String after, int limit) {}

    private static PageQuery pagination(GatewayRequest request) {
        Map<String, List<String>> query;
        try {
            query = request.queryParams();
        } catch (IllegalArgumentException e) {
            throw Failure.invalid(null, "Invalid pagination query.");
        }
        if (!Set.of("limit", "after").containsAll(query.keySet())
                || query.values().stream().anyMatch(v -> v.size() != 1))
            throw Failure.invalid(null, "Invalid pagination query.");
        String limit = query.getOrDefault("limit", List.of("20")).getFirst();
        if (limit.isEmpty() || limit.length() > 3 || !limit.chars().allMatch(c -> c >= '0' && c <= '9'))
            throw Failure.invalid("limit", "Expected a limit from 1 to 100.");
        int count = Integer.parseInt(limit);
        if (count < 1 || count > 100) throw Failure.invalid("limit", "Expected a limit from 1 to 100.");
        return new PageQuery(query.containsKey("after") ? query.get("after").getFirst() : null, count);
    }

    private static void noQuery(GatewayRequest request) {
        if (request.query() != null && !request.query().isEmpty())
            throw Failure.invalid(null, "Unsupported job query.");
    }

    private ObjectNode readObject(GatewayRequest request) {
        if (request.body().length > maxRequest) throw Failure.tooLarge();
        var types = request.headerValues("content-type");
        if (types.size() != 1 || !JsonContentType.matches(types.getFirst()))
            throw new Failure(
                    415, "invalid_request_error", "unsupported_media_type", null, "Expected application/json.");
        var obj = OpenAiChatJson.requestObject(request.body());
        if (obj == null) throw Failure.invalid(null, "Expected a single UTF-8 JSON object.");
        return obj;
    }

    static Failure changed() {
        return new Failure(
                409,
                "invalid_request_error",
                "job_provider_changed",
                null,
                "The original job or file route has changed.");
    }

    private static Failure notFound() {
        return new Failure(404, "invalid_request_error", "job_not_found", null, "Job not found.");
    }
}
