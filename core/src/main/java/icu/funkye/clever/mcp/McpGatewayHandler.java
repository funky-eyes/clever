package icu.funkye.clever.mcp;

import icu.funkye.clever.CleverVersion;
import icu.funkye.clever.audit.SecurityAuditService;
import icu.funkye.clever.audit.SecurityAuditService.Outcome;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.AuthenticationStoreUnavailableException;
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
import icu.funkye.clever.upstream.UpstreamResolutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.UnknownHostException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

public final class McpGatewayHandler implements GatewayHandler {
    public static final String PROTOCOL_VERSION = "2026-07-28";
    static final String SERVER_VERSION = CleverVersion.VERSION;
    private static final int CACHE_TTL_MS = 0;
    private static final int PLUGIN_POLICY_DENIED = -32004;
    private static final Logger LOG = LoggerFactory.getLogger(McpGatewayHandler.class);
    private static final long FAILURE_LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(10);
    static final AtomicLong LAST_FAILURE_LOG_NANOS = new AtomicLong();
    private static final ObjectMapper JSON = JsonMapper.builderWithJackson2Defaults()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private final McpRequestValidator validator = new McpRequestValidator(JSON, PROTOCOL_VERSION);
    private final McpGatewayService service;
    private final AuthService authService;
    private final boolean authRequired;
    private final SubscriptionService subscriptions;
    private final String serverId;
    private final PlatformRuntimeMetrics metrics;
    private final PluginPipeline plugins;
    private final McpSnapshotAccess snapshotAccess;

    /** Classify only a fully validated cancellation; other notifications retain their existing route. */
    public static boolean isCancelledNotification(GatewayRequest request) {
        try {
            McpEnvelope envelope = new McpRequestValidator(JSON, PROTOCOL_VERSION).validate(request);
            return envelope.notification() && "notifications/cancelled".equals(envelope.method());
        } catch (McpProtocolException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/McpGatewayHandler.java:55", invalid);
            return false;
        }
    }

    /** Classify only a fully validated extension notification; removed and malformed methods remain unchanged. */
    public static boolean isExtensionNotification(GatewayRequest request) {
        try {
            McpEnvelope envelope = new McpRequestValidator(JSON, PROTOCOL_VERSION).validate(request);
            return envelope.notification() && !"notifications/cancelled".equals(envelope.method());
        } catch (McpProtocolException invalid) {
            // The selected handler will produce the original protocol error once.
            return false;
        }
    }

    /** Classify one fully validated message for the HTTP and MCP routing stages. */
    public static icu.funkye.clever.routing.Router.McpMessageKind classifyHttpCandidate(GatewayRequest request) {
        try {
            McpEnvelope envelope = new McpRequestValidator(JSON, PROTOCOL_VERSION).validate(request);
            if (envelope.notification())
                return "notifications/cancelled".equals(envelope.method())
                        ? icu.funkye.clever.routing.Router.McpMessageKind.CANCELLATION
                        : icu.funkye.clever.routing.Router.McpMessageKind.EXTENSION;
            return "prompts/get".equals(envelope.method()) || "resources/read".equals(envelope.method())
                    ? icu.funkye.clever.routing.Router.McpMessageKind.LOCAL_READ
                    : icu.funkye.clever.routing.Router.McpMessageKind.OTHER;
        } catch (McpProtocolException invalid) {
            return icu.funkye.clever.routing.Router.McpMessageKind.OTHER;
        }
    }

    /** Returns a local fetch target only after full body and singleton metadata validation. */
    public static java.util.Optional<String> validatedLocalFetchTarget(GatewayRequest request, String method) {
        try {
            McpEnvelope envelope = new McpRequestValidator(JSON, PROTOCOL_VERSION).validate(request);
            if (envelope.notification() || !method.equals(envelope.method())) return java.util.Optional.empty();
            String field = "resources/read".equals(method) ? "uri" : "prompts/get".equals(method) ? "name" : null;
            if (field == null || !envelope.params().path(field).isTextual()) return java.util.Optional.empty();
            return java.util.Optional.of(envelope.params().path(field).asText());
        } catch (McpProtocolException invalid) {
            return java.util.Optional.empty();
        }
    }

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
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcp/McpGatewayHandler.java:136", e);
                if (snapshotAccess != null && e.isOidcSnapshotTransition()) {
                    return observed("other", "internal_error", started, snapshotUnavailable());
                }
                return observed("other", "client_error", started, unauthorized(e.getMessage()));
            } catch (SnapshotUnavailableException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcp/McpGatewayHandler.java:143", e);
                return observed("other", "internal_error", started, snapshotUnavailable());
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcp/McpGatewayHandler.java:147", e);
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
            SecurityAuditService.localDecision(Outcome.ACCESS_DENIED);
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
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/McpGatewayHandler.java:171", e);
            ObjectNode error = rpcError(e.id(), e.rpcCode(), e.getMessage());
            if (e.data() != null) ((ObjectNode) error.get("error")).set("data", e.data());
            return observed("other", "client_error", started, GatewayResponse.json(e.httpStatus(), error.toString()));
        }

        String method = envelope.method();
        if ("tools/call".equals(method) && !envelope.notification())
            icu.funkye.clever.routing.Router.markDirectToolCallStarted(envelope.id());
        if (initialView != null && initialView.snapshot().pluginPolicy() == null && plugins.hasInstalledPlugins()) {
            return observed(method, "internal_error", started, snapshotUnavailable());
        }
        if (initialView != null && initialView.snapshot().pluginPolicy() != null) {
            var policy = initialView.snapshot().pluginPolicy();
            try {
                policy.requireProductionSafeMcpMethod(method);
            } catch (IllegalStateException unavailable) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcp/McpGatewayHandler.java:187", unavailable);
                // The router may have inspected an older generation. Never resolve
                // active bindings against a later collation-unproven snapshot.
                return observed(method, "internal_error", started, snapshotUnavailable());
            }
        }
        // A notification can execute an MCP policy hook even though it has no
        // business response. Recheck immediately before that hook, and again
        // afterwards, so revoked or changed state cannot be used silently.
        if (envelope.notification() && !notificationViewIsCurrent(request, initialView))
            return observed(method, "internal_error", started, snapshotUnavailable());
        try {
            plugins.beforeMcp(
                    method,
                    envelope.notification(),
                    request.principal(),
                    serverId,
                    "model",
                    initialView == null ? null : initialView.snapshot().pluginPolicy());
        } catch (PluginExecutionException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/McpGatewayHandler.java:203", e);
            String outcome = e.kind() == PluginExecutionException.Kind.DENIED ? "client_error" : "internal_error";
            if (envelope.notification()) {
                if (!notificationViewIsCurrent(request, initialView))
                    return observed(method, "internal_error", started, snapshotUnavailable());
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
            if (!notificationViewIsCurrent(request, initialView))
                return observed(method, "internal_error", started, snapshotUnavailable());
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
                UpstreamResolutionException resolutionFailure = upstreamResolutionFailure(e);
                if (resolutionFailure != null) return upstreamResolutionResponse(method, started);
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcp/McpGatewayHandler.java:273", e);
                ObjectNode error = rpcError(envelope.id(), e.code(), e.getMessage());
                if (e.data() != null) ((ObjectNode) error.get("error")).set("data", e.data());
                int httpStatus = isMissingRequiredCapability(e) ? 400 : 200;
                return observed(method, mcpOutcome(e), started, GatewayResponse.json(httpStatus, error.toString()));
            } catch (Exception e) {
                UpstreamResolutionException resolutionFailure = upstreamResolutionFailure(e);
                if (resolutionFailure != null) return upstreamResolutionResponse(method, started);
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcp/McpGatewayHandler.java:280", e);
                logUnexpectedFailure(method, e);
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
                        case "server/discover" -> {
                            ObjectNode result = discover(envelope.id(), request);
                            if (initialView != null) {
                                McpSnapshotAccess.View current = snapshotAccess.current(request, initialView);
                                if (initialView.snapshot() != current.snapshot()
                                        || !initialView.principal().equals(current.principal())) {
                                    throw new SnapshotUnavailableException();
                                }
                            }
                            yield result;
                        }
                        case "tools/list" ->
                            list(envelope.id(), method, "tools", service.listTools(request, initialView));
                        case "resources/list" ->
                            list(envelope.id(), method, "resources", service.listResources(request, initialView));
                        case "resources/templates/list" ->
                            list(
                                    envelope.id(),
                                    method,
                                    "resourceTemplates",
                                    service.listResourceTemplates(request, initialView));
                        case "prompts/list" ->
                            list(envelope.id(), method, "prompts", service.listPrompts(request, initialView));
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
                                                    request,
                                                    initialView)));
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
                                                    request,
                                                    initialView)));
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
            JsonNode toolError = response.path("result").path("isError");
            String outcome = "tools/call".equals(method) && toolError.isBoolean() && toolError.booleanValue()
                    ? "tool_error"
                    : "success";
            return observed(method, outcome, started, GatewayResponse.json(200, response.toString()));
        } catch (AuthenticationStoreUnavailableException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error("MCP authentication store unavailable", e);
            return observed(method, "internal_error", started, snapshotUnavailable());
        } catch (SnapshotUnavailableException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/McpGatewayHandler.java:403", e);
            return observed(method, "internal_error", started, snapshotUnavailable());
        } catch (AuthenticationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/McpGatewayHandler.java:407", e);
            if (snapshotAccess != null && e.isOidcSnapshotTransition()) {
                if ("tools/call".equals(method)) {
                    ObjectNode error = rpcError(
                            envelope.id(),
                            -32003,
                            "Authorization changed during Tool execution; do not retry automatically");
                    ((ObjectNode) error.get("error"))
                            .putObject("data")
                            .put("outcome", "unknown")
                            .put("retryable", false);
                    return observed(method, "rejected", started, GatewayResponse.json(200, error.toString()));
                }
                return observed(method, "internal_error", started, snapshotUnavailable());
            }
            return observed(method, "client_error", started, unauthorized(e.getMessage()));
        } catch (McpServiceException e) {
            UpstreamResolutionException resolutionFailure = upstreamResolutionFailure(e);
            if (resolutionFailure != null) return upstreamResolutionResponse(method, started);
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/McpGatewayHandler.java:425", e);
            ObjectNode error = rpcError(envelope.id(), e.code(), e.getMessage());
            if (e.data() != null) ((ObjectNode) error.get("error")).set("data", e.data());
            int httpStatus =
                    (e.code() == McpRequestValidator.HEADER_MISMATCH || isMissingRequiredCapability(e)) ? 400 : 200;
            return observed(method, mcpOutcome(e), started, GatewayResponse.json(httpStatus, error.toString()));
        } catch (UpstreamResolutionException e) {
            return upstreamResolutionResponse(method, started);
        } catch (UnsupportedOperationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/McpGatewayHandler.java:433", e);
            return observed(
                    method,
                    "client_error",
                    started,
                    GatewayResponse.json(
                            404, rpcError(envelope.id(), -32601, e.getMessage()).toString()));
        } catch (Exception e) {
            UpstreamResolutionException resolutionFailure = upstreamResolutionFailure(e);
            if (resolutionFailure != null) return upstreamResolutionResponse(method, started);
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/McpGatewayHandler.java:442", e);
            logUnexpectedFailure(method, e);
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

    static void logUnexpectedFailure(String method, Exception failure) {
        long now = System.nanoTime();
        long previous = LAST_FAILURE_LOG_NANOS.get();
        if (previous != 0 && now - previous < FAILURE_LOG_INTERVAL_NANOS) return;
        if (!LAST_FAILURE_LOG_NANOS.compareAndSet(previous, now == 0 ? 1 : now)) return;
        String safeMethod =
                switch (method == null ? "" : method) {
                    case "server/discover",
                            "tools/list",
                            "tools/call",
                            "resources/list",
                            "resources/read",
                            "resources/templates/list",
                            "prompts/list",
                            "prompts/get",
                            "tasks/get",
                            "tasks/update",
                            "tasks/cancel",
                            "subscriptions/listen" -> method;
                    default -> "other";
                };
        Class<?> type = failure.getClass();
        String safeType = type == java.io.IOException.class
                ? "java.io.IOException"
                : type == java.net.ConnectException.class
                        ? "java.net.ConnectException"
                        : type == java.net.http.HttpTimeoutException.class
                                ? "java.net.http.HttpTimeoutException"
                                : type == IllegalStateException.class
                                        ? "java.lang.IllegalStateException"
                                        : type == IllegalArgumentException.class
                                                ? "java.lang.IllegalArgumentException"
                                                : type == NullPointerException.class
                                                        ? "java.lang.NullPointerException"
                                                        : type == RuntimeException.class
                                                                ? "java.lang.RuntimeException"
                                                                : "other";
        LOG.warn("MCP request failed: method={}, exceptionType={}", safeMethod, safeType);
    }

    private static UpstreamResolutionException upstreamResolutionFailure(Throwable failure) {
        java.util.Set<Throwable> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (Throwable current = failure; current != null && seen.add(current); current = current.getCause()) {
            if (current instanceof UpstreamResolutionException resolution) return resolution;
            if (current instanceof UnknownHostException unknownHost) {
                return UpstreamResolutionException.forUnknownHost(unknownHost.getMessage(), failure);
            }
        }
        return null;
    }

    private GatewayResponse upstreamResolutionResponse(String method, long started) {
        return observed(
                method,
                "upstream_error",
                started,
                GatewayResponse.problem(502, "bad_gateway", "Bad Gateway", "The upstream host could not be resolved"));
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

    private boolean notificationViewIsCurrent(GatewayRequest request, McpSnapshotAccess.View initialView) {
        if (initialView == null) return true;
        try {
            McpSnapshotAccess.View current = snapshotAccess.current(request, initialView);
            return initialView.snapshot() == current.snapshot()
                    && initialView.principal().equals(current.principal());
        } catch (Exception unavailable) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/McpGatewayHandler.java:524", unavailable);
            return false;
        }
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
