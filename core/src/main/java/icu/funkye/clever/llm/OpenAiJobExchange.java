package icu.funkye.clever.llm;

import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.JsonContentType;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.apache.hc.core5.http.ContentType;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;

import static icu.funkye.clever.llm.OpenAiApi.Failure;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** All provider reads and the single mutation for one request share its deadline and cancellation. */
final class OpenAiJobExchange {
    private final LlmCallerAccess access;
    private final ApacheLlmTransport http;
    private final OpenAiResourceTransport transport;
    final AuthService.ApiCaller caller;
    final String team;
    private final GatewayRequest request;
    private final int maxResponse;
    private final long deadline;

    OpenAiJobExchange(
            LlmCallerAccess access,
            ApacheLlmTransport http,
            AzureOpenAi azure,
            GatewayRequest request,
            Duration timeout,
            int maxResponse)
            throws Exception {
        this.access = access;
        this.http = http;
        this.transport = new OpenAiResourceTransport(access, azure);
        this.request = request;
        this.deadline = System.nanoTime() + timeout.toNanos();
        this.maxResponse = maxResponse;
        caller = access.verify(request);
        team = LlmCallerAccess.team(caller.current());
    }

    LlmRegistry.Route primary(String alias, LlmRegistry.Capability capability) throws Exception {
        return access.candidates(caller, alias).stream()
                .filter(route -> route.priority() == 0
                        && route.capability() == capability
                        && OpenAiResourceTransport.supports(route.adapter()))
                .findFirst()
                .orElse(null);
    }

    LlmRegistry.Route select(String alias, LlmRegistry.Capability capability) throws Exception {
        if (alias != null) {
            if (alias.isBlank() || alias.length() > 128) throw Failure.invalid("model", "Invalid job model alias.");
            var route = primary(alias, capability);
            if (route == null) throw Failure.invalid("model", "Expected a model alias for this job capability.");
            return route;
        }
        LlmRegistry.Route selected = null;
        for (var item : access.discover(caller)) {
            var route = primary(item.name(), capability);
            if (route == null) continue;
            if (selected != null) throw Failure.invalid("model", "Select the batch alias with X-Clever-Model.");
            selected = route;
        }
        if (selected == null) throw new LlmCallerAccess.Denied();
        return selected;
    }

    ObjectNode json(
            LlmRegistry.Route route, String method, String path, ObjectNode body, LlmCallerStore.Recheck ownership)
            throws Exception {
        return parse(send(route, method, path, body, false, maxResponse, ownership), body != null);
    }

    ObjectNode outputMetadata(LlmRegistry.Route route, String nativeId, LlmCallerStore.Recheck ownership)
            throws Exception {
        var reply = send(
                route, "GET", "files/" + OpenAiFilesWire.upstreamId(nativeId), null, false, maxResponse, ownership);
        return reply.statusCode() == 404 ? null : parse(reply, false);
    }

    private static ObjectNode parse(ApacheLlmTransport.Response response, boolean creating) throws Exception {
        if (!(response.statusCode() == 201 && creating))
            OpenAiChatAdapter.checkStatus(response.statusCode(), response.headers());
        var types = response.headers().allValues("content-type");
        if (types.size() != 1 || !JsonContentType.matches(types.getFirst())) throw Failure.provider();
        var object = OpenAiChatJson.object(response.body());
        if (object == null) throw Failure.provider();
        return object;
    }

    byte[] input(LlmRegistry.Route route, LlmFileStore.Entry entry, int limit, LlmCallerStore.Recheck ownership)
            throws Exception {
        if (entry.bytes() < 1 || entry.bytes() > Math.min(limit, maxResponse))
            throw Failure.invalid("file_id", "Job input exceeds the supported JSONL size or is empty.");
        var path = "files/" + OpenAiFilesWire.upstreamId(entry.upstreamId()) + "/content";
        var response = send(route, "GET", path, null, true, (int) entry.bytes(), ownership);
        OpenAiChatAdapter.checkStatus(response.statusCode(), response.headers());
        OpenAiFilesWire.contentLength(response.headers(), (int) entry.bytes());
        if (response.body().length != entry.bytes()) throw Failure.provider();
        return response.body();
    }

    private ApacheLlmTransport.Response send(
            LlmRegistry.Route route,
            String method,
            String path,
            ObjectNode body,
            boolean content,
            int maxBytes,
            LlmCallerStore.Recheck ownership)
            throws Exception {
        byte[] bytes = body == null ? new byte[0] : JSON.writeValueAsBytes(body);
        var outgoing = transport.prepare(
                caller,
                route,
                method,
                path,
                bytes,
                "POST".equals(method) ? ContentType.APPLICATION_JSON : null,
                content ? "application/octet-stream" : "application/json",
                deadline,
                request.requestAborted(),
                ownership);
        return http.send(outgoing, OpenAiResourceTransport.remaining(deadline), maxBytes, request.requestAborted());
    }
}
