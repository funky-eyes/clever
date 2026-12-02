package icu.funkye.clever.llm;

import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.llm.OpenAiApi.Failure;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.JsonContentType;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.apache.hc.core5.http.ContentType;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.NoSuchElementException;
import java.util.UUID;

/** OpenAI Files projected onto durable, team-owned handles and their original provider. */
final class OpenAiFiles {
    private static final byte[] NO_BODY = {};
    private final LlmCallerAccess callers;
    private final LlmFileStore store;
    private final ApacheLlmTransport http;
    private final Duration timeout;
    private final int maxUploadBytes;
    private final int maxResponseBytes;
    private final OpenAiStreams streams;

    OpenAiFiles(
            LlmCallerAccess callers,
            LlmFileStore store,
            ApacheLlmTransport http,
            Duration timeout,
            int maxUploadBytes,
            int maxResponseBytes,
            OpenAiStreams streams) {
        this.callers = callers;
        this.store = store;
        this.http = http;
        this.timeout = timeout;
        this.maxUploadBytes = maxUploadBytes;
        this.maxResponseBytes = maxResponseBytes;
        this.streams = streams;
    }

    GatewayResponse upload(GatewayRequest request) throws Exception {
        var caller = callers.verify(request);
        LlmCallerAccess.team(caller.current());
        requireNoQuery(request);
        var upload = OpenAiFilesWire.upload(request, maxUploadBytes);
        var route = uploadRoute(caller, request);
        return callers.dispatch(caller, route, (credential, model, adapter, base, secret) -> {
            var outgoing = outgoing(base, "files", secret, "POST", request.body(), upload.type(), "application/json");
            var response = http.send(outgoing, timeout, maxResponseBytes, request.requestAborted());
            var object = providerJson(response, true);
            var remote = OpenAiFilesWire.metadata(object, upload.filename(), upload.purpose(), upload.size());
            var entry = new LlmFileStore.Entry(
                    "file-" + UUID.randomUUID().toString().replace("-", ""),
                    route.teamId(),
                    route.alias(),
                    route.modelId(),
                    route.providerId(),
                    route.providerVersion(),
                    remote.upstreamId(),
                    upload.filename(),
                    upload.purpose(),
                    upload.size(),
                    remote.createdAt(),
                    remote.status(),
                    remote.expiresAt());
            store.insert(entry);
            return OpenAiApi.json(200, OpenAiFilesWire.json(entry, entry.status(), entry.expiresAt()));
        });
    }

    private LlmRegistry.Route uploadRoute(AuthService.ApiCaller caller, GatewayRequest request) throws Exception {
        var names = request.headerValues("x-clever-model");
        if (!names.isEmpty()) {
            if (names.size() != 1
                    || names.getFirst().isBlank()
                    || names.getFirst().length() > 128)
                throw Failure.invalid("model", "Expected one Files alias in X-Clever-Model.");
            var route = primary(caller, names.getFirst());
            if (route == null) throw Failure.invalid("model", "Expected an OpenAI Files alias.");
            return route;
        }
        LlmRegistry.Route selected = null;
        for (var alias : callers.discover(caller)) {
            var candidate = primary(caller, alias.name());
            if (candidate == null) continue;
            if (selected != null) throw Failure.invalid("model", "Select a Files alias with X-Clever-Model.");
            selected = candidate;
        }
        if (selected == null) throw new LlmCallerAccess.Denied();
        return selected;
    }

    private LlmRegistry.Route primary(AuthService.ApiCaller caller, String alias) throws Exception {
        return callers.candidates(caller, alias).stream()
                .filter(route -> route.priority() == 0
                        && route.capability() == LlmRegistry.Capability.FILES
                        && "openai".equals(route.adapter()))
                .findFirst()
                .orElse(null);
    }

    GatewayResponse list(GatewayRequest request) throws Exception {
        var caller = callers.verify(request);
        var team = LlmCallerAccess.team(caller.current());
        requireNoBody(request);
        var listing = OpenAiFilesWire.listing(request);
        LlmFileStore.Page page;
        try {
            int fetch = Math.min(listing.limit(), Math.max(1, maxResponseBytes / 64));
            page = store.list(
                    team, caller.credentialId(), listing.purpose(), listing.after(), listing.ascending(), fetch);
        } catch (NoSuchElementException invalidCursor) {
            throw Failure.invalid("after", "Unknown file cursor.");
        }
        var body = OpenAiChatJson.JSON.createObjectNode().put("object", "list");
        var data = body.putArray("data");
        boolean more = page.hasMore();
        body.put("has_more", false);
        if (page.data().isEmpty()) {
            body.putNull("first_id");
            body.putNull("last_id");
        } else {
            var first = page.data().getFirst();
            body.put("first_id", first.id()).put("last_id", first.id());
            long size = OpenAiChatJson.JSON.writeValueAsBytes(body).length;
            for (var entry : page.data()) {
                var file = OpenAiFilesWire.json(entry, entry.status(), entry.expiresAt());
                size += OpenAiChatJson.JSON.writeValueAsBytes(file).length + (data.isEmpty() ? 0 : 1);
                if (size > maxResponseBytes) {
                    if (data.isEmpty()) throw Failure.provider();
                    more = true;
                    break;
                }
                data.add(file);
                body.put("last_id", entry.id());
            }
        }
        return OpenAiApi.json(200, body.put("has_more", more));
    }

    GatewayResponse get(GatewayRequest request) throws Exception {
        return existing(request, (entry, base, secret) -> {
            var outgoing = read(base, entry, secret, false);
            var response = http.send(outgoing, timeout, maxResponseBytes, request.requestAborted());
            var body = providerJson(response, false);
            var remote = OpenAiFilesWire.metadata(body, entry.filename(), entry.purpose(), entry.bytes());
            if (!entry.upstreamId().equals(remote.upstreamId()) || entry.createdAt() != remote.createdAt())
                throw Failure.provider();
            return OpenAiApi.json(200, OpenAiFilesWire.json(entry, remote.status(), remote.expiresAt()));
        });
    }

    GatewayResponse content(GatewayRequest request) throws Exception {
        return existing(
                request,
                (entry, base, secret) -> streams.openFileContent(
                        read(base, entry, secret, true),
                        entry.bytes(),
                        request.requestAborted(),
                        System.nanoTime() + timeout.toNanos()));
    }

    GatewayResponse delete(GatewayRequest request) throws Exception {
        return existing(request, (entry, base, secret) -> {
            var outgoing = outgoing(base, path(entry), secret, "DELETE", NO_BODY, null, "application/json");
            var response = http.send(outgoing, timeout, maxResponseBytes, request.requestAborted());
            if (response.statusCode() == 404) {
                // Reconcile a confirmed absence even if a previous deletion lost its acknowledgement.
                store.remove(entry.teamId(), entry.id());
                throw notFound();
            }
            var body = providerJson(response, false);
            if (!"file".equals(body.path("object").textValue())
                    || !entry.upstreamId().equals(body.path("id").textValue())
                    || !body.path("deleted").isBoolean()
                    || !body.path("deleted").booleanValue()) throw Failure.provider();
            store.remove(entry.teamId(), entry.id());
            return OpenAiApi.json(
                    200,
                    OpenAiChatJson.JSON
                            .createObjectNode()
                            .put("id", entry.id())
                            .put("object", "file")
                            .put("deleted", true));
        });
    }

    @FunctionalInterface
    private interface FileOperation {
        GatewayResponse run(LlmFileStore.Entry entry, URI base, String secret) throws Exception;
    }

    private GatewayResponse existing(GatewayRequest request, FileOperation operation) throws Exception {
        var caller = callers.verify(request);
        String team = LlmCallerAccess.team(caller.current());
        requireNoBody(request);
        requireNoQuery(request);
        String id = request.pathParam("id");
        if (!OpenAiFilesWire.publicId(id)) throw notFound();
        var entry = store.find(team, id).orElseThrow(OpenAiFiles::notFound);
        if (entry.expiresAt() != null && entry.expiresAt() <= Instant.now().getEpochSecond()) throw notFound();
        var route = primary(caller, entry.alias());
        if (route == null
                || !entry.modelId().equals(route.modelId())
                || !entry.providerId().equals(route.providerId())
                || entry.providerVersion() != route.providerVersion())
            throw new Failure(
                    409,
                    "invalid_request_error",
                    "file_provider_changed",
                    null,
                    "The original file provider configuration has changed.");
        return callers.dispatch(caller, route, (credential, model, adapter, base, secret) -> {
            if (!store.originVisible(team, credential, entry.id())) throw notFound();
            return operation.run(entry, base, secret);
        });
    }

    private static void requireNoQuery(GatewayRequest request) {
        if (request.query() != null && !request.query().isEmpty())
            throw Failure.invalid(null, "Unsupported file query.");
    }

    private static void requireNoBody(GatewayRequest request) {
        if (request.body().length != 0)
            throw Failure.invalid(null, "This file operation expects an empty request body.");
    }

    static Failure notFound() {
        return new Failure(404, "invalid_request_error", "file_not_found", "file_id", "File not found.");
    }

    private static String path(LlmFileStore.Entry entry) {
        return "files/" + OpenAiFilesWire.upstreamId(entry.upstreamId());
    }

    private static ApacheLlmTransport.Request read(URI base, LlmFileStore.Entry entry, String secret, boolean content) {
        String path = path(entry) + (content ? "/content" : "");
        return outgoing(
                base, path, secret, "GET", NO_BODY, null, content ? "application/octet-stream" : "application/json");
    }

    static ApacheLlmTransport.Request outgoing(
            URI base, String path, String secret, String method, byte[] body, ContentType type, String accept) {
        if (secret == null || secret.isEmpty() || !secret.chars().allMatch(c -> c >= 33 && c <= 126))
            throw Failure.provider();
        var headers = new HashMap<String, String>();
        headers.put("Authorization", "Bearer " + secret);
        headers.put("Accept", accept);
        if (type != null) headers.put("Content-Type", type.toString());
        return new ApacheLlmTransport.Request(OpenAiChatAdapter.endpoint(base, path), headers, body, type, method);
    }

    private static ObjectNode providerJson(ApacheLlmTransport.Response response, boolean upload) throws Exception {
        if (response.statusCode() == 404 && !upload) throw notFound();
        if (!(upload && response.statusCode() == 201))
            OpenAiChatAdapter.checkStatus(response.statusCode(), response.headers());
        var types = response.headers().allValues("content-type");
        if (types.size() != 1 || !JsonContentType.matches(types.getFirst())) throw Failure.provider();
        var result = OpenAiChatJson.object(response.body());
        if (result == null) throw Failure.provider();
        return result;
    }
}
