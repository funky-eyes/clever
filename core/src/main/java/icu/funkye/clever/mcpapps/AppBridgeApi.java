package icu.funkye.clever.mcpapps;

import icu.funkye.clever.CleverVersion;
import icu.funkye.clever.audit.SecurityAuditService;
import icu.funkye.clever.audit.SecurityAuditService.Operation;
import icu.funkye.clever.auth.AccessPolicy;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.management.ApiSecurity;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * MCP Apps host bridge. A bridge session is only a short-lived security binding; every RPC reloads the
 * virtual server and re-authorizes the current principal before reusing the normal scoped MCP execution path.
 */
public final class AppBridgeApi {
    private static final ObjectMapper JSON = JsonMapper.builderWithJackson2Defaults()
            .enable(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();
    private static final String HOST_SESSION_HEADER = "Mcp-Session-Id";
    private static final String HOST_NAME = "clever";
    private static final String HOST_VERSION = CleverVersion.VERSION;
    private static final Set<String> DISPLAY_MODES = Set.of("inline", "fullscreen", "pip");

    @FunctionalInterface
    public interface ScopedServiceFactory {
        AppBridgeScopedMcpService forServer(ServerRecord server);
    }

    private final AuthService auth;
    private final ServerStore servers;
    private final McpAppsPolicy policy;
    private final AppBridgeSessionService sessions;
    private final ScopedServiceFactory scopedServices;
    private final LongSupplier clock;

    public AppBridgeApi(
            AuthService auth,
            ServerStore servers,
            McpAppsPolicy policy,
            AppBridgeSessionService sessions,
            ScopedServiceFactory scopedServices) {
        this(auth, servers, policy, sessions, scopedServices, System::currentTimeMillis);
    }

    AppBridgeApi(
            AuthService auth,
            ServerStore servers,
            McpAppsPolicy policy,
            AppBridgeSessionService sessions,
            ScopedServiceFactory scopedServices,
            LongSupplier clock) {
        this.auth = Objects.requireNonNull(auth, "auth");
        this.servers = Objects.requireNonNull(servers, "servers");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.scopedServices = Objects.requireNonNull(scopedServices, "scopedServices");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public void register(Router router) {
        register(router, SecurityAuditService.disabled());
    }

    public void register(Router router, SecurityAuditService securityAudit) {
        router.post(
                "/appbridge/sessions",
                securityAudit.authentication(
                        Operation.APPBRIDGE, ApiSecurity.authenticated(auth, this::createAuthorized)));
        router.post(
                "/appbridge/sessions/{id}/rpc",
                securityAudit.authentication(
                        Operation.APPBRIDGE, ApiSecurity.authenticated(auth, this::rpcAuthorized)));
    }

    GatewayResponse createAuthorized(GatewayRequest request) throws Exception {
        if (!policy.enabled()) return ApiSecurity.error(404, "MCP Apps is disabled");
        Principal principal = request.principal();
        if (!principal.hasPermission("resources.read")) {
            SecurityAuditService.localDecision(SecurityAuditService.Outcome.ACCESS_DENIED);
            return ApiSecurity.error(403, "Missing permission: resources.read");
        }
        ObjectNode body;
        String principalSubject;
        String resourceUri;
        String serverId;
        String hostSessionId;
        String workloadId;
        try {
            body = parseObject(request);
            principalSubject = AppBridgeSessionService.requirePrincipalSubject(principal.subject());
            resourceUri = AppBridgeSessionService.requireResourceUri(requiredText(body, "resourceUri"));
            serverId = AppBridgeSessionService.requireServerId(requiredText(body, "serverId"));
            hostSessionId = AppBridgeSessionService.requireHostSessionId(requiredHeader(request, HOST_SESSION_HEADER));
            workloadId = AppBridgeSessionService.requireOptionalWorkloadId(currentWorkloadId(principal));
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java:103", e);
            return ApiSecurity.error(400, e.getMessage());
        }

        ServerAccess access = currentServer(principal, serverId);
        if (access.error() != null) return access.error();
        ServerRecord server = access.server();
        AppBridgeScopedMcpService scoped = scopedServices.forServer(server);

        // The Host already knows resourceUri from Tool linkage. Stable MCP Apps permits UI-only resources to be
        // omitted from resources/list, so bootstrap authorizes the real resources/read operation first and does not
        // consume a separate resources/list policy/rate-limit event.
        GatewayResponse readPolicyError = beforeCreationDataPlane(scoped, "resources/read", request);
        if (readPolicyError != null) return readPolicyError;

        // A locally cached list descriptor remains useful as a fail-closed preflight when present, but it is optional.
        // No upstream list operation is performed here: RegistryMcpGatewayService.listResources reads the scoped
        // catalog, and zero matches is a valid stable MCP Apps state for UI-only resources.
        ArrayNode descriptors;
        try {
            descriptors = matchingResourceDescriptors(scoped.listResources(request), resourceUri);
        } catch (McpServiceException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java:126", e);
            int status = creationStatus(e.code());
            String message = status >= 500 ? "AppBridge resource discovery failed" : safeMessage(e);
            return ApiSecurity.error(status, message);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java:132", e);
            return ApiSecurity.error(500, "AppBridge resource discovery failed");
        }
        if (descriptors.size() > 1) return ApiSecurity.error(409, "Ambiguous UI resource");
        if (descriptors.size() == 1) {
            JsonNode descriptor = descriptors.get(0);
            try {
                policy.validateUiResource(
                        resourceUri, textOrNull(descriptor, "mimeType"), descriptor.get("extensionMetadata"));
            } catch (IllegalArgumentException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java:143", e);
                return ApiSecurity.error(400, e.getMessage());
            }
        }

        // The authoritative APP read decides whether the exact URI can be routed and rendered in the current Server
        // scope. Its content metadata takes precedence over list metadata and is validated before session persistence.
        try {
            ObjectNode params = JSON.createObjectNode().put("uri", resourceUri);
            readValidatedAppResource(scoped, resourceUri, params, request);
        } catch (McpServiceException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java:155", e);
            int status = creationStatus(e.code());
            String message = status >= 500 ? "AppBridge resource execution failed" : safeMessage(e);
            return ApiSecurity.error(status, message);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java:161", e);
            // Invalid/malicious read content is a provider/runtime contract failure and must not be misclassified as
            // caller input. The authoritative APP read has already crossed current Server and entity authorization.
            return ApiSecurity.error(500, "AppBridge resource execution failed");
        }

        AppBridgeSession session;
        try {
            session = sessions.create(
                    principalSubject, workloadId, hostSessionId, server.id(), resourceUri, clock.getAsLong());
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java:173", e);
            // Defense in depth for non-request bindings that changed after the adapter-level validation above.
            return ApiSecurity.error(400, e.getMessage());
        }
        ObjectNode response = JSON.createObjectNode();
        response.put("appSessionId", session.id());
        response.put("serverId", session.serverId());
        response.put("resourceUri", session.resourceUri());
        response.put("expiresAt", session.expiresAt());
        return GatewayResponse.json(201, response.toString());
    }

    GatewayResponse rpcAuthorized(GatewayRequest request) throws Exception {
        if (!policy.enabled()) return ApiSecurity.error(404, "MCP Apps is disabled");
        ObjectNode body;
        try {
            body = parseObject(request);
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java:192", e);
            return rpcError(null, -32600, e.getMessage());
        }
        JsonNode id = body.get("id");
        if (!"2.0".equals(body.path("jsonrpc").asText())) return rpcError(id, -32600, "Invalid JSON-RPC envelope");
        if (id != null && !(id.isTextual() || id.isNumber())) {
            return rpcError(null, -32600, "JSON-RPC id must be a string or number");
        }
        String method = body.path("method").asText("");
        if (method.isBlank()) return rpcError(id, -32600, "JSON-RPC method is required");
        boolean hasId = body.has("id");
        boolean supportedMethod = allowedMethod(method);
        boolean declaredNotification = notificationMethod(method);
        if (declaredNotification && hasId) {
            return rpcError(id, -32600, method + " must not contain id");
        }
        if (!supportedMethod && hasId) {
            return rpcError(id, -32601, "Unsupported AppBridge method");
        }
        // Per JSON-RPC, every no-id method envelope is a notification. Request-only methods such as tools/call are
        // therefore never dispatched without an id, but they still cross authentication/session and MCP_PRE_REQUEST
        // policy so fire-and-forget traffic cannot bypass policy/rate-limit enforcement.
        boolean notification = !hasId;
        boolean dispatchable = supportedMethod && (!notification || declaredNotification);
        JsonNode rawParams = body.get("params");
        boolean invalidNotificationParams = notification && rawParams != null && !rawParams.isObject();
        if (!notification && rawParams != null && !rawParams.isObject()) {
            return rpcError(id, -32602, "AppBridge params must be an object");
        }
        JsonNode params = rawParams != null && rawParams.isObject() ? rawParams : JSON.createObjectNode();
        if ("ui/initialize".equals(method)) {
            try {
                validateInitializeParams(params);
            } catch (McpServiceException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java:227", e);
                return rpcError(id, e.code(), safeMessage(e));
            }
        }

        Principal principal = request.principal();
        // resources.read is the session-level capability: without current access to the UI resource that minted
        // the session, no AppBridge RPC is allowed to keep using that session, including ping or tools/call.
        // Check before lookup so permission revocation cannot become a session-existence oracle. Notifications are
        // one-way after envelope recognition, so authorization failure is represented only by stopping execution.
        if (!principal.hasPermission("resources.read")) {
            SecurityAuditService.localDecision(SecurityAuditService.Outcome.ACCESS_DENIED);
            return notification
                    ? emptyNotificationResponse()
                    : ApiSecurity.error(403, "Missing permission: resources.read");
        }
        if (!notification && "tools/call".equals(method) && !principal.hasPermission("tools.read")) {
            SecurityAuditService.localDecision(SecurityAuditService.Outcome.ACCESS_DENIED);
            return ApiSecurity.error(403, "Missing permission: tools.read");
        }
        String requiredPermission = notification ? null : permissionFor(method);
        if (requiredPermission != null && !principal.hasPermission(requiredPermission)) {
            SecurityAuditService.localDecision(SecurityAuditService.Outcome.ACCESS_DENIED);
            // Deliberately precedes session lookup: revoked callers cannot use the endpoint as a session-existence
            // oracle.
            return ApiSecurity.error(403, "Missing permission: " + requiredPermission);
        }

        String principalSubject;
        String hostSessionId;
        String appSessionId;
        String workloadId;
        try {
            principalSubject = AppBridgeSessionService.requirePrincipalSubject(principal.subject());
            hostSessionId = AppBridgeSessionService.requireHostSessionId(requiredHeader(request, HOST_SESSION_HEADER));
            appSessionId = AppBridgeSessionService.requireBridgeSessionId(request.pathParam("id"));
            workloadId = AppBridgeSessionService.requireOptionalWorkloadId(currentWorkloadId(principal));
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java:263", e);
            return notification ? emptyNotificationResponse() : ApiSecurity.error(400, e.getMessage());
        }
        Optional<AppBridgeSession> resolved;
        try {
            resolved = sessions.resolve(appSessionId, principalSubject, workloadId, hostSessionId, clock.getAsLong());
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java:271", e);
            return notification ? emptyNotificationResponse() : ApiSecurity.error(400, e.getMessage());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java:275", e);
            if (notification) return emptyNotificationResponse();
            throw e;
        }
        if (resolved.isEmpty()) {
            return notification ? emptyNotificationResponse() : ApiSecurity.error(404, "AppBridge session not found");
        }
        AppBridgeSession session = resolved.orElseThrow();

        ServerAccess access;
        AppBridgeScopedMcpService scoped;
        try {
            access = currentServer(principal, session.serverId());
            if (access.error() != null) {
                return notification ? emptyNotificationResponse() : access.error();
            }
            scoped = scopedServices.forServer(access.server());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java:294", e);
            if (notification) return emptyNotificationResponse();
            throw e;
        }

        // Match the main MCP transport ordering: after authentication and Virtual Server resolution, global MCP
        // policy runs before touching scoped catalog data. A deny therefore cannot trigger tool/resource discovery.
        try {
            scoped.beforeAppRequest(method, notification, request);
        } catch (McpServiceException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java:305", e);
            if (notification) return emptyNotificationResponse();
            return rpcError(id, e.code(), safeMessage(e));
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java:310", e);
            if (notification) return emptyNotificationResponse();
            return rpcError(id, -32603, "AppBridge policy evaluation failed");
        }

        // Invalid notification params still receive no JSON-RPC response, but policy has already observed the event.
        // Do not let malformed ui/notifications/initialized mutate lifecycle state.
        if (invalidNotificationParams) return emptyNotificationResponse();

        if ("ui/initialize".equals(method) && session.lifecycleState() == AppBridgeLifecycleState.INITIALIZED) {
            return rpcError(id, -32600, "AppBridge session is already initialized");
        }
        if ("ui/notifications/initialized".equals(method)
                && session.lifecycleState() == AppBridgeLifecycleState.CREATED) {
            // JSON-RPC notifications never receive an error response. Ignore an out-of-order completion signal;
            // the state remains CREATED, so the caller still cannot enter the interactive phase.
            return emptyNotificationResponse();
        }
        if (requiresInitializedLifecycle(method) && session.lifecycleState() != AppBridgeLifecycleState.INITIALIZED) {
            if (notification) return emptyNotificationResponse();
            return rpcError(id, -32600, "AppBridge session is not initialized");
        }

        GatewayResponse bindingError = currentSessionResource(scoped, session, request);
        if (bindingError != null) {
            return notification ? emptyNotificationResponse() : bindingError;
        }

        // Unsupported extension notifications and request-only methods without id are intentionally no-ops, but only
        // after the same session/server/policy/lifecycle/resource closure as supported AppBridge notifications.
        if (!dispatchable) return emptyNotificationResponse();

        try {
            return switch (method) {
                case "ui/initialize" -> {
                    // The envelope and stable handshake capability shapes were validated before any authorization/store
                    // work. Win/confirm the lifecycle CAS before consulting discovery so a stale cross-replica
                    // initialize
                    // cannot read the APP tool catalog. Only publish INITIALIZE_READY after all fallible discovery
                    // succeeds.
                    ObjectNode result = initializeResult(params);
                    Optional<AppBridgeSession> started = sessions.beginInitialization(session, clock.getAsLong());
                    if (started.isEmpty()) {
                        yield rpcError(id, -32600, "AppBridge session cannot be initialized");
                    }
                    if (principal.hasPermission("tools.read")
                            && principal.hasPermission("tools.execute")
                            && !scoped.listAppTools(request).isEmpty()) {
                        ((ObjectNode) result.get("hostCapabilities")).putObject("serverTools");
                    }
                    if (sessions.markInitializationReady(started.orElseThrow(), clock.getAsLong())
                            .isEmpty()) {
                        yield rpcError(id, -32600, "AppBridge session cannot be initialized");
                    }
                    yield rpcSuccess(id, result);
                }
                case "ui/notifications/initialized" -> {
                    sessions.completeInitialization(session, clock.getAsLong());
                    yield emptyNotificationResponse();
                }
                case "ping" -> rpcSuccess(id, JSON.createObjectNode());
                case "tools/list" -> {
                    ObjectNode result = JSON.createObjectNode();
                    result.set("tools", scoped.listAppTools(request));
                    yield rpcSuccess(id, result);
                }
                case "tools/call" -> {
                    String name = params.path("name").asText("");
                    if (name.isBlank()) yield rpcError(id, -32602, "Tool name is required");
                    yield rpcSuccess(id, scoped.callAppTool(name, params, request));
                }
                case "resources/list" -> {
                    ObjectNode result = JSON.createObjectNode();
                    result.set("resources", scoped.listResources(request));
                    yield rpcSuccess(id, result);
                }
                case "resources/templates/list" -> {
                    ObjectNode result = JSON.createObjectNode();
                    result.set("resourceTemplates", scoped.listAppResourceTemplates(request));
                    yield rpcSuccess(id, result);
                }
                case "resources/read" -> {
                    String uri = params.path("uri").asText("");
                    if (uri.isBlank()) yield rpcError(id, -32602, "Resource URI is required");
                    yield rpcSuccess(id, readValidatedAppResource(scoped, uri, params, request));
                }
                case "prompts/list" -> {
                    ObjectNode result = JSON.createObjectNode();
                    result.set("prompts", scoped.listPrompts(request));
                    yield rpcSuccess(id, result);
                }
                case "notifications/message" -> emptyNotificationResponse();
                default -> throw new IllegalStateException("validated AppBridge method escaped dispatch");
            };
        } catch (McpServiceException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java:406", e);
            if (notification) return emptyNotificationResponse();
            return rpcError(id, e.code(), safeMessage(e));
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java:411", e);
            if (notification) return emptyNotificationResponse();
            return rpcError(id, -32603, "AppBridge execution failed");
        }
    }

    private JsonNode readValidatedAppResource(
            AppBridgeScopedMcpService scoped, String uri, JsonNode params, GatewayRequest request) throws Exception {
        JsonNode result = scoped.readAppResource(uri, params, request);
        if (uri == null || !uri.regionMatches(true, 0, "ui://", 0, 5)) return result;

        JsonNode content = uniqueResourceContent(result, uri);
        if (content == null) {
            throw new McpServiceException(-32603, "AppBridge UI resource response is invalid");
        }
        try {
            validateResourceContentShape(content);
            ObjectNode extensionMetadata = McpAppsMetadataNormalizer.normalize(null, content.get("_meta"));
            policy.validateUiResource(
                    uri, textOrNull(content, "mimeType"), extensionMetadata.isEmpty() ? null : extensionMetadata);
        } catch (IllegalArgumentException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java:433", invalid);
            throw new McpServiceException(-32603, "AppBridge UI resource response is invalid");
        }
        return result;
    }

    private static void validateInitializeParams(JsonNode params) throws McpServiceException {
        JsonNode protocolVersion = params.get("protocolVersion");
        if (protocolVersion == null
                || !protocolVersion.isTextual()
                || protocolVersion.asText().isBlank()) {
            throw new McpServiceException(-32602, "MCP Apps protocolVersion is required");
        }
        JsonNode appInfo = params.get("appInfo");
        if (appInfo == null
                || !appInfo.isObject()
                || !appInfo.path("name").isTextual()
                || appInfo.path("name").asText().isBlank()
                || !appInfo.path("version").isTextual()
                || appInfo.path("version").asText().isBlank()) {
            throw new McpServiceException(-32602, "MCP Apps appInfo must contain name and version");
        }
        JsonNode appCapabilities = params.get("appCapabilities");
        if (appCapabilities == null || !appCapabilities.isObject()) {
            throw new McpServiceException(-32602, "MCP Apps appCapabilities must be an object");
        }
        validateAppCapabilities(appCapabilities);
    }

    private static void validateAppCapabilities(JsonNode appCapabilities) throws McpServiceException {
        JsonNode experimental = appCapabilities.get("experimental");
        if (experimental != null) {
            if (!experimental.isObject()) {
                throw new McpServiceException(-32602, "MCP Apps appCapabilities.experimental must be an object");
            }
            var fields = experimental.properties().iterator();
            while (fields.hasNext()) {
                var entry = fields.next();
                if (!entry.getValue().isObject()) {
                    throw new McpServiceException(
                            -32602, "MCP Apps appCapabilities.experimental values must be objects");
                }
            }
        }

        JsonNode tools = appCapabilities.get("tools");
        if (tools != null) {
            if (!tools.isObject()) {
                throw new McpServiceException(-32602, "MCP Apps appCapabilities.tools must be an object");
            }
            JsonNode listChanged = tools.get("listChanged");
            if (listChanged != null && !listChanged.isBoolean()) {
                throw new McpServiceException(-32602, "MCP Apps appCapabilities.tools.listChanged must be boolean");
            }
        }

        JsonNode modes = appCapabilities.get("availableDisplayModes");
        if (modes != null) {
            if (!modes.isArray()) {
                throw new McpServiceException(
                        -32602, "MCP Apps appCapabilities.availableDisplayModes must be an array");
            }
            for (JsonNode mode : modes) {
                if (!mode.isTextual() || !DISPLAY_MODES.contains(mode.asText())) {
                    throw new McpServiceException(
                            -32602, "MCP Apps availableDisplayModes entries must be inline, fullscreen or pip");
                }
            }
        }
    }

    private static ObjectNode initializeResult(JsonNode params) {
        ObjectNode result = JSON.createObjectNode();
        String requestedVersion = params.path("protocolVersion").asText();
        result.put(
                "protocolVersion",
                McpAppsPolicy.EXTENSION_VERSION.equals(requestedVersion)
                        ? requestedVersion
                        : McpAppsPolicy.EXTENSION_VERSION);
        ObjectNode hostInfo = result.putObject("hostInfo");
        hostInfo.put("name", HOST_NAME);
        hostInfo.put("version", HOST_VERSION);
        result.putObject("hostCapabilities");
        // Every live AppBridge session is anchored to a currently-readable UI resource, so resource proxying is
        // always available here. listChanged is omitted because AppBridge does not yet forward change notifications.
        ((ObjectNode) result.get("hostCapabilities")).putObject("serverResources");
        result.putObject("hostContext");
        return result;
    }

    private GatewayResponse beforeCreationDataPlane(
            AppBridgeScopedMcpService scoped, String method, GatewayRequest request) {
        try {
            scoped.beforeAppRequest(method, false, request);
            return null;
        } catch (McpServiceException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java:530", e);
            int status = creationStatus(e.code());
            String message = status >= 500 ? "AppBridge policy evaluation failed" : safeMessage(e);
            return ApiSecurity.error(status, message);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java:536", e);
            return ApiSecurity.error(500, "AppBridge policy evaluation failed");
        }
    }

    private static int creationStatus(int code) {
        return switch (code) {
            case -32601, -32602 -> 404;
            case -32003 -> 403;
            case -32002 -> 409;
            case -32004 -> 504;
            case -32603 -> 500;
            default -> code >= -32099 && code <= -32000 ? 502 : 400;
        };
    }

    private ServerAccess currentServer(Principal principal, String serverId) throws Exception {
        ServerRecord server = serverId == null ? null : servers.get(serverId).orElse(null);
        if (server != null
                && server.enabled()
                && principal.authenticated()
                && !AccessPolicy.canSee(principal, server.visibility(), server.teamId(), server.ownerId())) {
            icu.funkye.clever.audit.SecurityAuditService.localDecision(
                    icu.funkye.clever.audit.SecurityAuditService.Outcome.ACCESS_DENIED);
        }
        if (server == null
                || !server.enabled()
                || !AccessPolicy.canSee(principal, server.visibility(), server.teamId(), server.ownerId())) {
            return new ServerAccess(null, ApiSecurity.error(404, "Server not found"));
        }
        if (principal.workloadIdentity() != null
                && !principal.workloadIdentity().allowsServer(server.id())) {
            SecurityAuditService.localDecision(SecurityAuditService.Outcome.ACCESS_DENIED);
            // Match /servers/{id}/mcp: a workload restriction is an existence-hiding Server fence, not merely RBAC.
            return new ServerAccess(null, ApiSecurity.error(404, "Server not found"));
        }
        if (!PermissionPolicy.can(principal, "servers.use", server.visibility(), server.teamId(), server.ownerId())) {
            SecurityAuditService.localDecision(SecurityAuditService.Outcome.ACCESS_DENIED);
            return new ServerAccess(null, ApiSecurity.error(403, "Missing permission for Server scope"));
        }
        return new ServerAccess(server, null);
    }

    private GatewayResponse currentSessionResource(
            AppBridgeScopedMcpService scoped, AppBridgeSession session, GatewayRequest request) {
        try {
            ArrayNode descriptors = matchingResourceDescriptors(scoped.listResources(request), session.resourceUri());
            if (descriptors.size() > 1) return ApiSecurity.error(404, "AppBridge session not found");
            if (descriptors.size() == 1) {
                JsonNode descriptor = descriptors.get(0);
                policy.validateUiResource(
                        session.resourceUri(), textOrNull(descriptor, "mimeType"), descriptor.get("extensionMetadata"));
            }
            // No list descriptor is valid for UI-only resources omitted per stable MCP Apps. Exact scoped resolution
            // (including Tool resourceUri linkage fallback) remains mandatory, so absence never bypasses authorization.
            scoped.validateAppResourceAccess(session.resourceUri(), request);
            return null;
        } catch (McpServiceException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java:586", e);
            // Loss of entity visibility/association is indistinguishable from an invalid session. Do not expose
            // whether the resource still exists outside the caller's current principal/server scope.
            if (e.code() == -32003 || e.code() == -32601 || e.code() == -32602) {
                return ApiSecurity.error(404, "AppBridge session not found");
            }
            return ApiSecurity.error(500, "AppBridge session validation failed");
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java:595", e);
            // A descriptor that is no longer a valid MCP Apps UI resource invalidates the session fail-closed.
            return ApiSecurity.error(404, "AppBridge session not found");
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java:600", e);
            return ApiSecurity.error(500, "AppBridge session validation failed");
        }
    }

    private static ArrayNode matchingResourceDescriptors(ArrayNode resources, String uri) {
        ArrayNode matches = JSON.createArrayNode();
        for (JsonNode resource : resources) {
            if (uri.equals(resource.path("uri").asText())) matches.add(resource.deepCopy());
        }
        return matches;
    }

    private static JsonNode uniqueResourceContent(JsonNode result, String uri) {
        if (result == null || !result.isObject()) return null;
        JsonNode contents = result.get("contents");
        if (contents == null || !contents.isArray() || contents.size() != 1) return null;
        JsonNode content = contents.get(0);
        if (content == null || !content.isObject()) return null;
        return uri.equals(content.path("uri").asText()) ? content : null;
    }

    private static void validateResourceContentShape(JsonNode content) {
        JsonNode text = content.get("text");
        JsonNode blob = content.get("blob");
        boolean hasText = text != null && !text.isNull();
        boolean hasBlob = blob != null && !blob.isNull();
        if (hasText == hasBlob) {
            throw new IllegalArgumentException("MCP Apps resource content must contain exactly one of text or blob");
        }
        if (hasText && !text.isTextual()) {
            throw new IllegalArgumentException("MCP Apps resource text must be a string");
        }
        if (hasBlob) {
            if (!blob.isTextual() || !validBase64(blob.asText())) {
                throw new IllegalArgumentException("MCP Apps resource blob must be a valid base64 string");
            }
        }
    }

    private static boolean validBase64(String value) {
        int length = value.length();
        if (length == 0) return true;
        int padding = 0;
        if (value.charAt(length - 1) == '=') {
            padding = 1;
            if (length > 1 && value.charAt(length - 2) == '=') padding = 2;
        }
        int dataLength = length - padding;
        for (int i = 0; i < dataLength; i++) {
            char ch = value.charAt(i);
            boolean valid = (ch >= 'A' && ch <= 'Z')
                    || (ch >= 'a' && ch <= 'z')
                    || (ch >= '0' && ch <= '9')
                    || ch == '+'
                    || ch == '/';
            if (!valid) return false;
        }
        for (int i = dataLength; i < length; i++) if (value.charAt(i) != '=') return false;
        if (padding > 0) {
            if ((length & 3) != 0) return false;
            int remainder = dataLength & 3;
            return (padding == 1 && remainder == 3) || (padding == 2 && remainder == 2);
        }
        return (length & 3) != 1;
    }

    private static boolean requiresInitializedLifecycle(String method) {
        return switch (method) {
            case "ui/initialize", "ui/notifications/initialized", "ping" -> false;
            default -> true;
        };
    }

    private static boolean notificationMethod(String method) {
        return switch (method) {
            case "notifications/message",
                    "ui/notifications/initialized",
                    "ui/notifications/size-changed",
                    "ui/notifications/sandbox-proxy-ready",
                    "ui/notifications/request-teardown" -> true;
            default -> false;
        };
    }

    private static boolean allowedMethod(String method) {
        return switch (method) {
            case "ui/initialize",
                    "ui/notifications/initialized",
                    "tools/list",
                    "tools/call",
                    "resources/list",
                    "resources/templates/list",
                    "resources/read",
                    "prompts/list",
                    "notifications/message",
                    "ping" -> true;
            default -> false;
        };
    }

    private static String permissionFor(String method) {
        return switch (method) {
            case "tools/list" -> "tools.read";
            case "tools/call" -> "tools.execute";
            case "resources/list", "resources/templates/list", "resources/read" -> "resources.read";
            case "prompts/list" -> "prompts.read";
            default -> null;
        };
    }

    private static ObjectNode parseObject(GatewayRequest request) {
        try {
            JsonNode parsed = JSON.readTree(request.body());
            if (parsed == null || !parsed.isObject()) throw new IllegalArgumentException("JSON object body required");
            return (ObjectNode) parsed;
        } catch (tools.jackson.core.JacksonException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java:718", e);
            throw new IllegalArgumentException("Invalid JSON body", e);
        }
    }

    private static String requiredText(ObjectNode body, String key) {
        JsonNode value = body.get(key);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException(key + " is required");
        }
        return value.asText().trim();
    }

    private static String requiredHeader(GatewayRequest request, String name) {
        String value = request.header(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " is required");
        return value.trim();
    }

    private static String currentWorkloadId(Principal principal) {
        return principal == null || principal.workloadIdentity() == null
                ? null
                : principal.workloadIdentity().id();
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    private static String safeMessage(Exception e) {
        return e.getMessage() == null || e.getMessage().isBlank() ? "AppBridge request failed" : e.getMessage();
    }

    private static GatewayResponse emptyNotificationResponse() {
        return new GatewayResponse(202, Map.of(), new byte[0]);
    }

    private static GatewayResponse rpcSuccess(JsonNode id, JsonNode result) {
        ObjectNode body = JSON.createObjectNode().put("jsonrpc", "2.0");
        if (id == null) body.putNull("id");
        else body.set("id", id.deepCopy());
        body.set("result", result == null ? JSON.nullNode() : result);
        return GatewayResponse.json(200, body.toString());
    }

    private static GatewayResponse rpcError(JsonNode id, int code, String message) {
        ObjectNode body = JSON.createObjectNode().put("jsonrpc", "2.0");
        if (id == null) body.putNull("id");
        else body.set("id", id.deepCopy());
        ObjectNode error = body.putObject("error");
        error.put("code", code);
        error.put("message", message == null || message.isBlank() ? "AppBridge request failed" : message);
        return GatewayResponse.json(200, body.toString());
    }

    private record ServerAccess(ServerRecord server, GatewayResponse error) {}
}
