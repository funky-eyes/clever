package icu.funkye.clever.llm;

import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.AuthenticationStoreUnavailableException;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.JsonContentType;
import icu.funkye.clever.routing.Router;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.sql.SQLException;
import java.util.Map;

/** OpenAI-compatible chat data plane. All public model names come from the caller's registry grants. */
public final class OpenAiApi {
    private static final Map<String, String> JSON_HEADERS = Map.of(
            "content-type", "application/json; charset=utf-8", "cache-control", "no-store", "pragma", "no-cache");
    private final LlmCallerAccess callers;
    private final OpenAiChatAdapter adapter;
    private final int maxRequestBytes;

    public OpenAiApi(LlmCallerAccess callers, OpenAiChatAdapter adapter, int maxRequestBytes) {
        this.callers = callers;
        this.adapter = adapter;
        this.maxRequestBytes = maxRequestBytes;
    }

    public void register(Router router) {
        router.get("/v1/models", guarded(this::models));
        router.post("/v1/chat/completions", guarded(this::chat));
    }

    private GatewayResponse models(GatewayRequest request) throws Exception {
        var result = OpenAiChatJson.JSON.createObjectNode().put("object", "list");
        var data = result.putArray("data");
        for (var alias : callers.discover(request)) {
            data.addObject()
                    .put("id", alias.name())
                    .put("object", "model")
                    .put("created", 0)
                    .put("owned_by", "clever");
        }
        return json(200, result);
    }

    private GatewayResponse chat(GatewayRequest request) throws Exception {
        var caller = callers.verify(request);
        if (request.body().length > maxRequestBytes) throw Failure.tooLarge();
        var types = request.headerValues("content-type");
        if (types.size() != 1 || !JsonContentType.matches(types.getFirst()))
            throw new Failure(
                    415, "invalid_request_error", "unsupported_media_type", null, "Expected application/json.");
        ObjectNode body = OpenAiChatJson.request(request.body());
        String alias = body.get("model").textValue();
        var usageKey = new LlmUsageStore.Key(java.util.UUID.randomUUID().toString(), 1);
        return callers.invoke(caller, alias, (credentialId, model, wire, base, key) -> {
            if (!"openai".equals(wire)) throw Failure.provider();
            return adapter.complete(body, model, base, key, request.requestAborted(), usageKey, credentialId);
        });
    }

    private static GatewayHandler guarded(GatewayHandler handler) {
        return request -> {
            try {
                return handler.handle(request);
            } catch (AuthenticationException e) {
                return error(
                        401, "authentication_error", "invalid_api_key", null, "A valid Clever API token is required.");
            } catch (LlmCallerAccess.Denied | LlmRegistry.Conflict e) {
                return error(403, "permission_error", "model_access_denied", "model", "Model access denied.");
            } catch (LlmQuotaStore.Exceeded e) {
                var response = error(429, "rate_limit_error", "quota_exceeded", null, "LLM quota exceeded.");
                if (e.retryAfter() == 0) return response;
                var headers = new java.util.HashMap<>(response.headers());
                headers.put("retry-after", Long.toString(e.retryAfter()));
                return response.withHeaders(headers);
            } catch (Failure e) {
                return error(e.status, e.type, e.code, e.param, e.getMessage());
            } catch (HttpTimeoutException e) {
                return error(504, "server_error", "upstream_timeout", null, "The model provider timed out.");
            } catch (IOException | IllegalArgumentException e) {
                return error(502, "server_error", "upstream_error", null, "The model provider request failed.");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return error(503, "server_error", "request_interrupted", null, "The request was interrupted.");
            } catch (AuthenticationStoreUnavailableException | SQLException e) {
                return error(
                        503,
                        "server_error",
                        "service_unavailable",
                        null,
                        "Model authorization is temporarily unavailable.");
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error("OpenAiApi.handle", e);
                return error(500, "server_error", "internal_error", null, "The request could not be completed.");
            }
        };
    }

    static GatewayResponse json(int status, JsonNode value) {
        return new GatewayResponse(status, JSON_HEADERS, OpenAiChatJson.JSON.writeValueAsBytes(value));
    }

    private static GatewayResponse error(int status, String type, String code, String param, String message) {
        ObjectNode body = OpenAiChatJson.JSON.createObjectNode();
        ObjectNode detail = body.putObject("error")
                .put("message", message)
                .put("type", type)
                .put("code", code);
        if (param == null) detail.putNull("param");
        else detail.put("param", param);
        var response = json(status, body);
        if (status != 401) return response;
        return response.withHeaders(Map.of(
                "content-type",
                "application/json; charset=utf-8",
                "cache-control",
                "no-store",
                "pragma",
                "no-cache",
                "www-authenticate",
                "Bearer"));
    }

    static final class Failure extends RuntimeException {
        final int status;
        final String type, code, param;

        Failure(int status, String type, String code, String param, String message) {
            super(message);
            this.status = status;
            this.type = type;
            this.code = code;
            this.param = param;
        }

        static Failure invalid(String param, String message) {
            return new Failure(400, "invalid_request_error", "invalid_request", param, message);
        }

        static Failure tooLarge() {
            return new Failure(
                    413,
                    "invalid_request_error",
                    "request_too_large",
                    null,
                    "The chat request exceeds the size limit.");
        }

        static Failure provider() {
            return new Failure(
                    502, "server_error", "upstream_error", null, "The model provider returned an invalid response.");
        }
    }
}
