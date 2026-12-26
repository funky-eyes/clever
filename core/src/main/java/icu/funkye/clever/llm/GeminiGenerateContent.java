package icu.funkye.clever.llm;

import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.JsonContentType;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static icu.funkye.clever.llm.OpenAiApi.Failure;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.whole;

/** The public Gemini protocol, backed by the same authorization and dispatch path as Chat. */
final class GeminiGenerateContent {
    private GeminiGenerateContent() {}

    record Request(
            GatewayRequest caller, String alias, boolean stream, ObjectNode nativeBody, VertexLlm.Publisher publisher) {
        ObjectNode routingBody() {
            var body = JSON.createObjectNode().put("model", alias).put("stream", stream);
            var cap = nativeBody.path("generationConfig").path("maxOutputTokens");
            if (whole(cap) && cap.canConvertToInt()) body.set("max_completion_tokens", cap);
            return body;
        }

        byte[] bridge(int maxBytes) {
            return GeminiGenerateRequest.translate(nativeBody, alias, stream, maxBytes);
        }
    }

    static GatewayRequest request(GatewayRequest request, int maxBytes) throws AuthenticationException {
        var parsed = parse(request, maxBytes);
        return new GatewayRequest(
                request.method(),
                request.path(),
                null,
                parsed.caller().headers(),
                parsed.bridge(maxBytes),
                request.remoteAddress(),
                request.pathParams(),
                request.principal(),
                request.requestAborted());
    }

    static Request parse(GatewayRequest request, int maxBytes) throws AuthenticationException {
        String action = request.pathParam("action");
        int split = action == null ? -1 : action.lastIndexOf(':');
        if (split <= 0 || split > 128) throw unknownAction();
        String model = action.substring(0, split);
        if (model.isBlank() || model.indexOf(':') >= 0 || model.indexOf('%') >= 0)
            throw Failure.invalid("model", "Invalid Gemini model alias.");
        boolean stream =
                switch (action.substring(split + 1)) {
                    case "generateContent" -> false;
                    case "streamGenerateContent" -> true;
                    default -> throw unknownAction();
                };
        validateQuery(request, stream);
        var headers = new HashMap<>(request.headers());
        var keys = headers.remove("x-goog-api-key");
        if (keys != null) {
            if (keys.size() != 1
                    || headers.containsKey("authorization")
                    || keys.getFirst().isEmpty()
                    || !keys.getFirst().chars().allMatch(c -> c >= 33 && c <= 126 && c != ','))
                throw new AuthenticationException("Expected one caller credential");
            headers.put("authorization", List.of("Bearer " + keys.getFirst()));
        }
        if (request.body().length > maxBytes) throw Failure.tooLarge();
        var types = request.headerValues("content-type");
        if (types.size() != 1 || !JsonContentType.matches(types.getFirst()))
            throw new Failure(
                    415, "invalid_request_error", "unsupported_media_type", null, "Expected application/json.");
        var body = OpenAiChatJson.requestObject(request.body());
        if (body == null) throw Failure.invalid(null, "Expected a single UTF-8 JSON object.");
        return new Request(
                request.withHeaders(headers),
                model,
                stream,
                body,
                VertexLlm.Publisher.parse(request.pathParam("project"), request.pathParam("location")));
    }

    private static Failure unknownAction() {
        return new Failure(404, "invalid_request_error", "operation_not_found", null, "Gemini operation not found.");
    }

    private static void validateQuery(GatewayRequest request, boolean stream) {
        Map<String, List<String>> query;
        try {
            query = request.queryParams();
        } catch (IllegalArgumentException invalid) {
            throw Failure.invalid(null, "Invalid Gemini query.");
        }
        if (!query.isEmpty() && !(stream && query.equals(Map.of("alt", List.of("sse")))))
            throw Failure.invalid(null, "Only the alt=sse streaming query is supported.");
    }

    static GatewayResponse response(GatewayResponse response, int maxResponseBytes) {
        if (response.status() >= 400) return failureResponse(response);
        if (response.streaming()) return GeminiGenerateResponse.stream(response, maxResponseBytes);
        try {
            var body = GeminiGenerateResponse.buffered(OpenAiChatJson.object(response.body()));
            var projected = OpenAiApi.json(response.status(), body);
            if (projected.body().length > maxResponseBytes) throw Failure.provider();
            return projected.withHeaders(response.headers());
        } catch (Failure invalid) {
            return OpenAiApi.json(502, error(502, null));
        }
    }

    static GatewayResponse failureResponse(GatewayResponse response) {
        if (response.status() < 400) return response;
        var body = OpenAiChatJson.object(response.body());
        String message =
                body == null ? null : body.path("error").path("message").stringValue(null);
        return OpenAiApi.json(response.status(), error(response.status(), message))
                .withHeaders(response.headers());
    }

    static ObjectNode error(int code, String message) {
        String status =
                switch (code) {
                    case 400, 413, 415, 422 -> "INVALID_ARGUMENT";
                    case 401 -> "UNAUTHENTICATED";
                    case 403 -> "PERMISSION_DENIED";
                    case 404 -> "NOT_FOUND";
                    case 409 -> "ABORTED";
                    case 429 -> "RESOURCE_EXHAUSTED";
                    case 502, 503 -> "UNAVAILABLE";
                    case 504 -> "DEADLINE_EXCEEDED";
                    default -> "INTERNAL";
                };
        var root = JSON.createObjectNode();
        root.putObject("error")
                .put("code", code)
                .put("status", status)
                .put("message", message == null ? "The model request could not be completed." : message);
        return root;
    }
}
