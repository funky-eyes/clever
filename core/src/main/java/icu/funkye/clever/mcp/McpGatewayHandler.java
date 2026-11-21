package icu.funkye.clever.mcp;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.CleverVersion;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.plugins.PluginExecutionException;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException;
import icu.funkye.clever.subscriptions.SubscriptionService;
import icu.funkye.clever.tasks.TaskCapability;

public final class McpGatewayHandler implements GatewayHandler {
    public static final String PROTOCOL_VERSION = "2026-07-28";
    static final String SERVER_VERSION = CleverVersion.VERSION;
    private static final int CACHE_TTL_MS = 0;
    private static final int PLUGIN_POLICY_DENIED = -32004;
    private static final ObjectMapper JSON =
            new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    private final McpRequestValidator validator = new McpRequestValidator(JSON, PROTOCOL_VERSION);
    private final McpGatewayService service;
    private final AuthService authService;
    private final boolean authRequired;
    private final SubscriptionService subscriptions;
    private final String serverId;
    private final PlatformRuntimeMetrics metrics;
    private final PluginPipeline plugins;
    private final McpSnapshotAccess snapshotAccess;

    public McpGatewayHandler() {
        this(McpGatewayService.empty(JSON), null, false);
    }

    public McpGatewayHandler(McpGatewayService service) {
        this(service, null, false);
    }

    public McpGatewayHandler(McpGatewayService service, AuthService authService, boolean authRequired) {
        this(service, authService, authRequired, null, null);
    }

    public McpGatewayHandler(
            McpGatewayService service,
            AuthService authService,
            boolean authRequired,
            SubscriptionService subscriptions,
            String serverId) {
        this(service, authService, authRequired, subscriptions, serverId, PlatformRuntimeMetrics.disabled());
    }

    public McpGatewayHandler(
            McpGatewayService service,
            AuthService authService,
            boolean authRequired,
            SubscriptionService subscriptions,
            String serverId,
            PlatformRuntimeMetrics metrics) {
        this(service, authService, authRequired, subscriptions, serverId, metrics, PluginPipeline.disabled());
    }

    public McpGatewayHandler(
            McpGatewayService service,
            AuthService authService,
            boolean authRequired,
            SubscriptionService subscriptions,
            String serverId,
            PlatformRuntimeMetrics metrics,
            PluginPipeline plugins) {
        this(service, authService, authRequired, subscriptions, serverId, metrics, plugins, null);
    }

    public McpGatewayHandler(
            McpGatewayService service,
            AuthService authService,
            boolean authRequired,
            SubscriptionService subscriptions,
            String serverId,
            PlatformRuntimeMetrics metrics,
            PluginPipeline plugins,
            McpSnapshotAccess snapshotAccess) {
        this.service = service;
        this.authService = authService;
        this.authRequired = authRequired;
        this.subscriptions = subscriptions;
        this.serverId = serverId;
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
        this.plugins = java.util.Objects.requireNonNull(plugins, "plugins");
        this.snapshotAccess = snapshotAccess;
    }

    @Override
    public GatewayResponse handle(GatewayRequest request) {
        long started = metrics.startTimer();
        McpSnapshotAccess.View initialView = null;
        if (authService != null || snapshotAccess != null) {
            Principal principal;
            try {
                if (snapshotAccess == null) {
                    principal = authService.authenticate(request);
                } else {
                    initialView = snapshotAccess.current(request);
                    principal = initialView.principal();
                }
            } catch (AuthenticationException e) {
                return observed("other", "client_error", started, unauthorized(e.getMessage()));
            } catch (SnapshotUnavailableException e) {
                return observed("other", "internal_error", started, snapshotUnavailable());
            } catch (Exception e) {
                if (snapshotAccess == null && e instanceof RuntimeException runtime) throw runtime;
                return observed("other", "internal_error", started, snapshotUnavailable());
            }
            if (authRequired && !principal.authenticated()) {
                return observed("other", "client_error", started, unauthorized("Authentication required"));
            }
            request = request.withPrincipal(principal);
        }
        Principal principal = request.principal();
        if (principal.workloadIdentity() != null
                && serverId == null
                && !principal.workloadIdentity().unrestrictedServers()) {
            return observed(
                    "other",
                    "client_error",
                    started,
                    forbidden("Workload is restricted to authorized Virtual Server endpoints"));
        }
        McpEnvelope envelope;
        try {
            envelope = validator.validate(request);
        } catch (McpProtocolException e) {
            ObjectNode error = rpcError(e.id(), e.rpcCode(), e.getMessage());
            if (e.data() != null) ((ObjectNode) error.get("error")).set("data", e.data());
            return observed("other", "client_error", started, GatewayResponse.json(e.httpStatus(), error.toString()));
        }

        String method = envelope.method();
        try {
            plugins.beforeMcp(method, envelope.notification(), request.principal(), serverId, "model");
        } catch (PluginExecutionException e) {
            String outcome = e.kind() == PluginExecutionException.Kind.DENIED ? "client_error" : "internal_error";
            if (envelope.notification()) {
                return observed(method, outcome, started, GatewayResponse.empty(202));
            }
            if (e.kind() == PluginExecutionException.Kind.DENIED) {
                return observed(
                        method,
                        outcome,
                        started,
                        GatewayResponse.json(
                                200,
                                rpcError(envelope.id(), PLUGIN_POLICY_DENIED, e.getMessage())
                                        .toString()));
            }
            return observed(
                    method,
                    outcome,
                    started,
                    GatewayResponse.json(
                            200,
                            rpcError(envelope.id(), -32603, "MCP policy evaluation failed")
                                    .toString()));
        }
        if (envelope.notification()) {
            return observed(method, "success", started, GatewayResponse.empty(202));
        }

        if ("subscriptions/listen".equals(method)) {
            // A selected Gateway may subscribe only to durable, root-scoped
            // Direct Proxy Tasks when that opt-in extension is actually active.
            // The SubscriptionService additionally enforces the exact selector,
            // Tool/Gateway ownership and a Task-only filter before any journal read.
            if (!request.headerValues("x-context-forge-gateway-id").isEmpty()
                    && (serverId != null
                            || !service.capabilities(request)
                                    .path("extensions")
                                    .path(TaskCapability.EXTENSION_ID)
                                    .isObject())) {
                return observed(
                        method,
                        "client_error",
                        started,
                        GatewayResponse.json(
                                404,
                                rpcError(envelope.id(), -32601, "Direct-proxy Task subscriptions are not enabled")
                                        .toString()));
            }
            if (subscriptions == null) {
                return observed(
                        method,
                        "client_error",
                        started,
                        GatewayResponse.json(
                                404,
                                rpcError(envelope.id(), -32601, "Method not found: subscriptions/listen")
                                        .toString()));
            }
            try {
                return observed(
                        method,
                        "success",
                        started,
                        subscriptions.listen(envelope.id(), envelope.params(), request, serverId));
            } catch (McpServiceException e) {
                ObjectNode error = rpcError(envelope.id(), e.code(), e.getMessage());
                if (e.data() != null) ((ObjectNode) error.get("error")).set("data", e.data());
                int httpStatus = isMissingRequiredCapability(e) ? 400 : 200;
                return observed(method, mcpOutcome(e), started, GatewayResponse.json(httpStatus, error.toString()));
            } catch (Exception e) {
                return observed(
                        method,
                        "internal_error",
                        started,
                        GatewayResponse.json(
                                200,
                                rpcError(envelope.id(), -32603, "Unable to establish subscription")
                                        .toString()));
            }
        }

        if (!methodAdvertised(method, service.capabilities(request))) {
            return observed(
                    method,
                    "client_error",
                    started,
                    GatewayResponse.json(
                            404,
                            rpcError(envelope.id(), -32601, "Method not found: " + method)
                                    .toString()));
        }

        try {
            ObjectNode response =
                    switch (method) {
                        case "server/discover" -> discover(envelope.id(), request);
                        case "tools/list" ->
                            list(envelope.id(), method, "tools", service.listTools(request, initialView));
                        case "resources/list" ->
                            list(envelope.id(), method, "resources", service.listResources(request));
                        case "resources/templates/list" ->
                            list(envelope.id(), method, "resourceTemplates", service.listResourceTemplates(request));
                        case "prompts/list" -> list(envelope.id(), method, "prompts", service.listPrompts(request));
                        case "tools/call" ->
                            result(
                                    envelope.id(),
                                    protocolResult(
                                            method,
                                            envelope.params(),
                                            service.callTool(
                                                    envelope.params()
                                                            .path("name")
                                                            .asText(),
                                                    envelope.params(),
                                                    request,
                                                    initialView)));
                        case "resources/read" ->
                            cacheableResult(
                                    envelope.id(),
                                    protocolResult(
                                            method,
                                            envelope.params(),
                                            service.readResource(
                                                    envelope.params()
                                                            .path("uri")
                                                            .asText(),
                                                    envelope.params(),
                                                    request)));
                        case "prompts/get" ->
                            result(
                                    envelope.id(),
                                    protocolResult(
                                            method,
                                            envelope.params(),
                                            service.getPrompt(
                                                    envelope.params()
                                                            .path("name")
                                                            .asText(),
                                                    envelope.params(),
                                                    request)));
                        case "tasks/get" ->
                            result(
                                    envelope.id(),
                                    protocolResult(
                                            method, envelope.params(), service.getTask(envelope.params(), request)));
                        case "tasks/update" ->
                            result(
                                    envelope.id(),
                                    protocolResult(
                                            method, envelope.params(), service.updateTask(envelope.params(), request)));
                        case "tasks/cancel" ->
                            result(
                                    envelope.id(),
                                    protocolResult(
                                            method, envelope.params(), service.cancelTask(envelope.params(), request)));
                        default -> null;
                    };
            if (response == null) {
                return observed(
                        method,
                        "client_error",
                        started,
                        GatewayResponse.json(
                                404,
                                rpcError(envelope.id(), -32601, "Method not found: " + method)
                                        .toString()));
            }
            return observed(method, "success", started, GatewayResponse.json(200, response.toString()));
        } catch (SnapshotUnavailableException e) {
            return observed(method, "internal_error", started, snapshotUnavailable());
        } catch (AuthenticationException e) {
            return observed(method, "client_error", started, unauthorized(e.getMessage()));
        } catch (McpServiceException e) {
            ObjectNode error = rpcError(envelope.id(), e.code(), e.getMessage());
            if (e.data() != null) ((ObjectNode) error.get("error")).set("data", e.data());
            int httpStatus =
                    (e.code() == McpRequestValidator.HEADER_MISMATCH || isMissingRequiredCapability(e)) ? 400 : 200;
            return observed(method, mcpOutcome(e), started, GatewayResponse.json(httpStatus, error.toString()));
        } catch (UnsupportedOperationException e) {
            return observed(
                    method,
                    "client_error",
                    started,
                    GatewayResponse.json(
                            404, rpcError(envelope.id(), -32601, e.getMessage()).toString()));
        } catch (Exception e) {
            return observed(
                    method,
                    "internal_error",
                    started,
                    GatewayResponse.json(
                            200,
                            rpcError(envelope.id(), -32603, "Gateway execution failed")
                                    .toString()));
        }
    }

    static boolean methodAdvertised(String method, JsonNode capabilities) {
        if (method == null) return false;
        if ("server/discover".equals(method) || "subscriptions/listen".equals(method)) return true;
        if (method.startsWith("tools/")) {
            return capabilities != null && capabilities.path("tools").isObject();
        }
        if (method.startsWith("resources/")) {
            return capabilities != null && capabilities.path("resources").isObject();
        }
        if (method.startsWith("prompts/")) {
            return capabilities != null && capabilities.path("prompts").isObject();
        }
        if (method.startsWith("tasks/")) {
            JsonNode tasks = capabilities == null
                    ? null
                    : capabilities.path("extensions").path(TaskCapability.EXTENSION_ID);
            return tasks != null && tasks.isObject() && tasks.isEmpty();
        }
        return true;
    }

    private GatewayResponse observed(String method, String outcome, long started, GatewayResponse response) {
        metrics.observeMcp(method, outcome, started);
        return response;
    }

    private static String mcpOutcome(McpServiceException error) {
        if (error.code() == -32600
                || error.code() == -32601
                || error.code() == -32602
                || error.code() == McpRequestValidator.HEADER_MISMATCH
                || isMissingRequiredCapability(error)) {
            return "client_error";
        }
        if (error.code() == -32001) return "upstream_error";
        return "internal_error";
    }

    private ObjectNode discover(JsonNode id, GatewayRequest request) throws McpServiceException {
        ObjectNode response = rpcResult(id);
        ObjectNode result = (ObjectNode) response.get("result");
        result.putArray("supportedVersions").add(PROTOCOL_VERSION);
        result.set("capabilities", service.capabilities(request));
        result.put("instructions", "Clever MCP gateway: stateless 2026-07-28 data plane");
        result.put("ttlMs", CACHE_TTL_MS);
        result.put("cacheScope", "private");
        ObjectNode serverInfo = result.withObject("_meta").withObject("io.modelcontextprotocol/serverInfo");
        serverInfo.put("name", "clever");
        serverInfo.put("version", SERVER_VERSION);
        McpResultSemantics.validateResultMeta(result);
        McpResultSemantics.validateCacheableResult("server/discover", result);
        McpResultSemantics.validateMethodResultShape("server/discover", result);
        return response;
    }

    private static ObjectNode list(JsonNode id, String method, String field, ArrayNode values)
            throws McpServiceException {
        ObjectNode response = rpcResult(id);
        ObjectNode result = (ObjectNode) response.get("result");
        result.set(field, values);
        result.put("ttlMs", CACHE_TTL_MS);
        result.put("cacheScope", "private");
        McpResultSemantics.validateResultMeta(result);
        McpResultSemantics.validateCacheableResult(method, result);
        McpResultSemantics.validateMethodResultShape(method, result);
        return response;
    }

    private static JsonNode protocolResult(String method, JsonNode params, JsonNode value) throws McpServiceException {
        JsonNode normalized = value;
        if (value instanceof ObjectNode object && !object.has("resultType")) {
            ObjectNode copy = object.deepCopy();
            copy.put("resultType", "complete");
            normalized = copy;
        }
        McpResultSemantics.validateResultMeta(normalized);
        McpResultSemantics.validateMethodResultShape(method, normalized);
        McpResultSemantics.requireResultCapabilities(method, params, normalized);
        return normalized;
    }

    private static ObjectNode cacheableResult(JsonNode id, JsonNode value) {
        ObjectNode response = result(id, value);
        JsonNode result = response.get("result");
        if (result instanceof ObjectNode object
                && "complete".equals(object.path("resultType").asText())) {
            JsonNode ttlMs = object.get("ttlMs");
            if (ttlMs == null
                    || !ttlMs.isIntegralNumber()
                    || ttlMs.bigIntegerValue().signum() < 0) {
                object.put("ttlMs", CACHE_TTL_MS);
            }
            JsonNode cacheScope = object.get("cacheScope");
            if (cacheScope == null
                    || !cacheScope.isTextual()
                    || !("private".equals(cacheScope.asText()) || "public".equals(cacheScope.asText()))) {
                object.put("cacheScope", "private");
            }
        }
        return response;
    }

    private static ObjectNode result(JsonNode id, JsonNode value) {
        ObjectNode response = JSON.createObjectNode();
        response.put("jsonrpc", "2.0");
        if (id == null) response.putNull("id");
        else response.set("id", id);
        response.set("result", value == null ? JSON.nullNode() : value);
        if (response.get("result") instanceof ObjectNode object && !object.has("resultType")) {
            object.put("resultType", "complete");
        }
        stampServerInfo(response.get("result"));
        return response;
    }

    private static ObjectNode rpcResult(JsonNode id) {
        ObjectNode response = JSON.createObjectNode();
        response.put("jsonrpc", "2.0");
        if (id == null) response.putNull("id");
        else response.set("id", id);
        ObjectNode result = response.putObject("result");
        result.put("resultType", "complete");
        stampServerInfo(result);
        return response;
    }

    private static void stampServerInfo(JsonNode result) {
        if (!(result instanceof ObjectNode object)) return;
        ObjectNode meta = object.withObject("_meta");
        ObjectNode serverInfo = meta.putObject("io.modelcontextprotocol/serverInfo");
        serverInfo.put("name", "clever");
        serverInfo.put("version", SERVER_VERSION);
    }

    private static GatewayResponse unauthorized(String message) {
        ObjectNode body = JSON.createObjectNode().put("detail", message == null ? "Unauthorized" : message);
        return new GatewayResponse(
                401,
                java.util.Map.of(
                        "content-type", "application/json; charset=utf-8",
                        "www-authenticate", "Bearer realm=\"clever-mcp\""),
                body.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static GatewayResponse snapshotUnavailable() {
        return GatewayResponse.json(503, "{\"detail\":\"Data-plane snapshot unavailable\"}");
    }

    private static GatewayResponse forbidden(String message) {
        ObjectNode body = JSON.createObjectNode().put("detail", message == null ? "Forbidden" : message);
        return GatewayResponse.json(403, body.toString());
    }

    private static ObjectNode rpcError(JsonNode id, int code, String message) {
        ObjectNode response = JSON.createObjectNode();
        response.put("jsonrpc", "2.0");
        if (id == null) response.putNull("id");
        else response.set("id", id);
        ObjectNode error = response.putObject("error");
        error.put("code", code);
        error.put("message", message == null ? "MCP error" : message);
        return response;
    }

    private static boolean isMissingRequiredCapability(McpServiceException error) {
        return error.code() == icu.funkye.clever.tasks.TaskCapability.MISSING_REQUIRED_CLIENT_CAPABILITY
                && error.data() != null
                && error.data().path("requiredCapabilities").isObject();
    }
}
