package icu.funkye.clever.localcatalog;

import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.a2a.A2AAgentStore;
import icu.funkye.clever.a2a.A2AMcpToolDescriptor;
import icu.funkye.clever.auth.AccessPolicy;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.grpc.GrpcMcpToolProvider;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.mcpapps.McpAppsMetadataNormalizer;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.plugins.PluginExecutionException;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.plugins.ToolPreviewOutputBudget;
import icu.funkye.clever.plugins.ToolPreviewSafeHeaders;
import icu.funkye.clever.registry.GatewayDirectProxySelector;
import icu.funkye.clever.registry.GatewayMode;
import icu.funkye.clever.registry.GatewayPreviewMetadata;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Opt-in, non-dispatching Tool Preview for local, federated, A2A and gRPC catalog projections.
 * Reads registered A2A metadata and version-fenced gRPC discovery snapshots only.
 * The sole plugin entry point is the explicitly trusted, bounded preview-only hook.
 * Never invokes live tools/call, A2A transport, gRPC unary RPCs or discovery endpoints.
 */
public final class LocalToolPreviewApi {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final ObjectReader STRICT_REQUEST = JSON.readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .with(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION);
    private static final BoundedJsonSchemaValidator VALIDATOR = new BoundedJsonSchemaValidator();
    private static final int MAX_PREVIEW_BODY_BYTES = 8 * 1024 * 1024;
    private static final List<String> ANNOTATION_HINTS =
            List.of("readOnlyHint", "destructiveHint", "idempotentHint", "openWorldHint");

    private final LocalCatalogStore catalog;
    private final RegistryStore registry;
    private final ServerStore servers;
    private final AuthService auth;
    private final McpAppsPolicy mcpApps;
    private final boolean enabled;
    private final PluginPipeline plugins;
    private final A2AAgentStore a2aAgents;
    private final GrpcMcpToolProvider grpcTools;

    /** Local-only compatibility constructor for existing users and tests. */
    public LocalToolPreviewApi(LocalCatalogStore catalog, AuthService auth, boolean enabled) {
        this(catalog, null, null, auth, new McpAppsPolicy(false), enabled);
    }

    /** Preserve unscoped preview construction for existing callers. */
    public LocalToolPreviewApi(
            LocalCatalogStore catalog,
            RegistryStore registry,
            AuthService auth,
            McpAppsPolicy mcpApps,
            boolean enabled) {
        this(catalog, registry, null, auth, mcpApps, enabled);
    }

    public LocalToolPreviewApi(
            LocalCatalogStore catalog,
            RegistryStore registry,
            ServerStore servers,
            AuthService auth,
            McpAppsPolicy mcpApps,
            boolean enabled) {
        this(catalog, registry, servers, auth, mcpApps, enabled, PluginPipeline.disabled());
    }

    public LocalToolPreviewApi(
            LocalCatalogStore catalog,
            RegistryStore registry,
            ServerStore servers,
            AuthService auth,
            McpAppsPolicy mcpApps,
            boolean enabled,
            PluginPipeline plugins) {
        this(catalog, registry, servers, auth, mcpApps, enabled, plugins, null, null);
    }

    public LocalToolPreviewApi(
            LocalCatalogStore catalog,
            RegistryStore registry,
            ServerStore servers,
            AuthService auth,
            McpAppsPolicy mcpApps,
            boolean enabled,
            PluginPipeline plugins,
            A2AAgentStore a2aAgents,
            GrpcMcpToolProvider grpcTools) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.registry = registry;
        this.servers = servers;
        this.auth = Objects.requireNonNull(auth, "auth");
        this.mcpApps = Objects.requireNonNull(mcpApps, "mcpApps");
        this.enabled = enabled;
        this.plugins = Objects.requireNonNull(plugins, "plugins");
        this.a2aAgents = a2aAgents;
        this.grpcTools = grpcTools;
    }

    /** Clever-specific setting takes precedence over the ContextForge alias; default is disabled. */
    public static LocalToolPreviewApi fromSystem(LocalCatalogStore catalog, AuthService auth) {
        return fromSystem(catalog, null, null, auth, new McpAppsPolicy(false));
    }

    public static LocalToolPreviewApi fromSystem(
            LocalCatalogStore catalog, RegistryStore registry, AuthService auth, McpAppsPolicy mcpApps) {
        return fromSystem(catalog, registry, null, auth, mcpApps);
    }

    public static LocalToolPreviewApi fromSystem(
            LocalCatalogStore catalog,
            RegistryStore registry,
            ServerStore servers,
            AuthService auth,
            McpAppsPolicy mcpApps) {
        return fromSystem(catalog, registry, servers, auth, mcpApps, PluginPipeline.disabled());
    }

    public static LocalToolPreviewApi fromSystem(
            LocalCatalogStore catalog,
            RegistryStore registry,
            ServerStore servers,
            AuthService auth,
            McpAppsPolicy mcpApps,
            PluginPipeline plugins) {
        return fromSystem(catalog, registry, servers, auth, mcpApps, plugins, null, null);
    }

    public static LocalToolPreviewApi fromSystem(
            LocalCatalogStore catalog,
            RegistryStore registry,
            ServerStore servers,
            AuthService auth,
            McpAppsPolicy mcpApps,
            PluginPipeline plugins,
            A2AAgentStore a2aAgents,
            GrpcMcpToolProvider grpcTools) {
        String raw = icu.funkye.clever.config.RuntimeSettings.getenv("CLEVER_TOOL_PREVIEW_ENABLED");
        if (raw == null || raw.isBlank())
            raw = icu.funkye.clever.config.RuntimeSettings.getenv("MCPGATEWAY_TOOL_PREVIEW_ENABLED");
        return new LocalToolPreviewApi(
                catalog, registry, servers, auth, mcpApps, "true".equalsIgnoreCase(raw), plugins, a2aAgents, grpcTools);
    }

    public void register(Router router) {
        if (!enabled) return; // no registered route means HTTP 404
        // ContextForge v1.0.11 uses a path-converter name: a federated Tool
        // may have multiple slash-separated path components.
        router.post("/tools/preview/{*name}", this::preview);
        router.post("/v1/tools/preview/{*name}", this::preview);
        if (servers != null) {
            router.post("/servers/{id}/tools/preview/{*name}", this::preview);
            router.post("/v1/servers/{id}/tools/preview/{*name}", this::preview);
        }
    }

    private GatewayResponse preview(GatewayRequest request) {
        final Principal principal;
        try {
            principal = auth.authenticate(request);
        } catch (AuthenticationException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolPreviewApi.java:197", invalid);
            return unauthorized();
        }
        if (!principal.authenticated()) return unauthorized();
        if (!principal.hasPermission("tools.preview")) {
            return error(403, "Missing permission: tools.preview");
        }
        try {
            // The virtual Server is an additional authorization boundary, not
            // merely a filter for name resolution. Apply the same visibility,
            // servers.use and workload grants as /servers/{id}/mcp.
            ServerRecord scope = null;
            String serverId = request.pathParam("id");
            if (serverId != null) {
                if (servers == null) return error(404, "Server not found");
                scope = servers.get(serverId).orElse(null);
                if (scope == null
                        || !scope.enabled()
                        || !AccessPolicy.canSee(principal, scope.visibility(), scope.teamId(), scope.ownerId())
                        || !workloadAllowsServer(principal, scope.id())) {
                    return error(404, "Server not found");
                }
                if (!PermissionPolicy.can(
                        principal, "servers.use", scope.visibility(), scope.teamId(), scope.ownerId())) {
                    return error(403, "Missing permission for Server scope");
                }
            }
            // ContextForge's direct proxy Gateway selector has no authorized
            // Clever equivalent. Never ignore it and silently select a different
            // Tool with the same name.
            try {
                if (GatewayDirectProxySelector.selectorId(request) != null) {
                    return error(400, "Direct gateway preview selection is unsupported");
                }
            } catch (IllegalArgumentException malformedSelector) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolPreviewApi.java:233",
                        malformedSelector);
                return error(400, "Invalid direct-proxy Gateway selector");
            }
            String name = request.pathParam("name");
            if (name == null || name.isBlank()) return error(404, "Tool not found");
            List<PreviewTarget> candidates = resolve(name, principal, scope);
            if (candidates.isEmpty()) return error(404, "Tool not found");
            // Do not silently prefer local over remote or one Gateway over another.
            // Exact tool name ambiguity is the same hazard as live tools/call.
            if (candidates.size() != 1) return error(400, "Ambiguous Tool");

            PreviewTarget tool = candidates.getFirst();
            ObjectNode suppliedArguments = arguments(request);
            String activeTeamId =
                    scope != null && scope.teamId() != null && !scope.teamId().isBlank()
                            ? scope.teamId()
                            : tool.teamId();
            PluginPipeline.ToolPreviewResult preview = plugins.previewTool(
                    name,
                    suppliedArguments,
                    principal,
                    scope == null ? null : scope.id(),
                    "model",
                    activeTeamId,
                    ToolPreviewSafeHeaders.fromRequest(request));
            JsonNode effectiveArguments = preview.arguments();
            ToolPreviewOutputBudget.check(effectiveArguments);
            JsonNode inputSchema =
                    tool.inputSchema() == null ? JSON.createObjectNode().put("type", "object") : tool.inputSchema();
            // Preview plugins cannot bypass the registered Tool's schema.
            BoundedJsonSchemaValidator.Validation result = VALIDATOR.validate(inputSchema, effectiveArguments);
            ObjectNode response = JSON.createObjectNode();
            response.put("validated", result.valid());
            response.set("resolvedArguments", effectiveArguments.deepCopy());
            ObjectNode target = response.putObject("target");
            target.put("kind", tool.kind());
            // Display only the name of a Gateway the caller may preview, not
            // its URL, headers, OAuth configuration or other credentials.
            if (tool.gatewayName() == null) target.putNull("gatewayName");
            else target.put("gatewayName", tool.gatewayName());
            ObjectNode annotations = response.putObject("annotations");
            for (String hint : ANNOTATION_HINTS) {
                JsonNode value =
                        tool.annotations() == null ? null : tool.annotations().get(hint);
                if (value != null && value.isBoolean()) annotations.put(hint, value.booleanValue());
                else annotations.putNull(hint);
            }
            ArrayNode hookNames = response.putArray("preHooksRun");
            for (String hook : preview.preHooksRun()) hookNames.add(hook);
            ArrayNode warnings = response.putArray("warnings");
            // The real TOOL_PRE_INVOKE stage is deliberately skipped, even
            // for plugins that additionally implement ToolPreviewSafePlugin.
            // Inform the caller of active policies that were not simulated.
            for (String pluginName : preview.skippedLiveHooks()) {
                warnings.addObject()
                        .put("code", "unsafe_hook_skipped")
                        .put("hook", "tool_pre_invoke")
                        .put("plugin", pluginName);
            }
            if (!result.valid()) {
                if (result.violations().isEmpty()) {
                    warnings.addObject().put("code", "invalid_arguments");
                } else {
                    for (BoundedJsonSchemaValidator.Violation violation :
                            result.violations().stream().limit(16).toList()) {
                        // Expose schema locations and keywords, not user values.
                        warnings.addObject()
                                .put("code", "invalid_arguments")
                                .put("path", violation.path())
                                .put("keyword", violation.keyword());
                    }
                }
            }
            // Jackson serializes directly into a capped UTF-8 output stream:
            // response.toString() would allocate an unbounded intermediate.
            return GatewayResponse.of(
                            200, "application/json; charset=utf-8", ToolPreviewOutputBudget.encodeResponse(response))
                    .withNoStore();
        } catch (ToolPreviewOutputBudget.Exceeded tooLarge) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolPreviewApi.java:314", tooLarge);
            return error(413, "Tool preview exceeds output size or complexity limit");
        } catch (IllegalArgumentException | IOException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolPreviewApi.java:318", invalid);
            return error(400, "Invalid Tool preview request");
        } catch (PluginExecutionException denied) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolPreviewApi.java:322", denied);
            return denied.kind() == PluginExecutionException.Kind.DENIED
                    ? error(403, "Tool preview blocked by plugin policy")
                    : error(503, "Tool preview plugin policy unavailable");
        } catch (Exception unavailable) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolPreviewApi.java:328", unavailable);
            return error(500, "Tool preview unavailable");
        }
    }

    static boolean workloadAllowsServer(Principal principal, String serverId) {
        return principal.workloadIdentity() == null
                || principal.workloadIdentity().allowsServer(serverId);
    }

    private List<PreviewTarget> resolve(String name, Principal principal, ServerRecord scope) throws Exception {
        List<PreviewTarget> matches = new ArrayList<>();
        LocalToolRecord local = catalog.findToolByName(name).orElse(null);
        if (local != null
                && local.enabled()
                && (scope == null || scope.toolIds().contains(local.id()))
                && PermissionPolicy.can(principal, "tools.preview", local.visibility(), local.teamId(), local.ownerId())
                && (!mcpApps.enabled() || mcpApps.modelVisible(local.extensionMetadata()))) {
            matches.add(new PreviewTarget("local", null, local.inputSchema(), local.annotations(), local.teamId()));
        }

        if (registry != null) {
            // Resolve only the matching Tool snapshots. Do not enumerate all Gateways
            // (which may include credentials, other tenants and unrelated registrations).
            // Tool/Server access and model visibility are checked BEFORE any Gateway
            // metadata row is read. Recheck each exact Gateway's current enabled/RBAC state;
            // cache it only for this request so same-name candidates sharing one
            // Gateway do not trigger repeated database work. No upstream secret
            // field is read or decrypted on the JDBC preview path.
            Map<String, Optional<GatewayPreviewMetadata>> checkedGateways = new LinkedHashMap<>();
            for (ToolRecord remote : registry.findToolsByName(name)) {
                if (!remote.enabled()
                        || remote.gatewayId() == null
                        || remote.gatewayId().isBlank()
                        || (scope != null && !scope.toolIds().contains(remote.id()))
                        || !PermissionPolicy.can(
                                principal, "tools.preview", remote.visibility(), remote.teamId(), remote.ownerId()))
                    continue;
                JsonNode descriptorExtension =
                        remote.descriptor() != null && remote.descriptor().isObject()
                                ? remote.descriptor().get("extensionMetadata")
                                : null;
                if (mcpApps.enabled()
                        && !mcpApps.modelVisible(
                                McpAppsMetadataNormalizer.normalize(descriptorExtension, remote.meta()))) continue;
                Optional<GatewayPreviewMetadata> gateway = checkedGateways.get(remote.gatewayId());
                if (gateway == null) {
                    gateway = registry.getGatewayPreviewMetadata(remote.gatewayId())
                            .filter(GatewayPreviewMetadata::enabled)
                            .filter(value -> value.mode() == GatewayMode.CATALOG)
                            .filter(candidate -> PermissionPolicy.can(
                                    principal,
                                    "tools.preview",
                                    candidate.visibility(),
                                    candidate.teamId(),
                                    candidate.ownerId()));
                    checkedGateways.put(remote.gatewayId(), gateway);
                }
                if (gateway.isEmpty()) continue;
                matches.add(new PreviewTarget(
                        "federated",
                        gateway.orElseThrow().name(),
                        remote.inputSchema(),
                        remote.annotations(),
                        remote.teamId()));
            }
        }
        // A2A is exposed as a generated MCP Tool named a2a_{agentName}.
        // Reuse the live MCP descriptor rather than duplicating its schema.
        if (a2aAgents != null && name.startsWith("a2a_") && principal.hasPermission("a2a.read")) {
            A2AAgentRecord agent =
                    a2aAgents.findByName(name.substring("a2a_".length())).orElse(null);
            if (agent != null
                    && agent.enabled()
                    && (scope == null || scope.a2aAgentIds().contains(agent.id()))
                    && PermissionPolicy.can(principal, "a2a.read", agent.visibility(), agent.teamId(), agent.ownerId())
                    && PermissionPolicy.can(
                            principal, "tools.preview", agent.visibility(), agent.teamId(), agent.ownerId())) {
                ObjectNode definition = A2AMcpToolDescriptor.describe(agent);
                matches.add(new PreviewTarget("a2a", null, definition.path("inputSchema"), null, agent.teamId()));
            }
        }

        // This is the same read-only, version-fenced reflection projection used
        // by live tools/list. GrpcMcpToolProvider.list never invokes the unary RPC.
        // No fresh Reflection request or discovery write occurs during preview.
        if (grpcTools != null && principal.hasPermission("grpc.read") && name.startsWith("grpc_")) {
            // Target only Service name prefixes and, for virtual Server routes,
            // only the associated Service IDs. Never materialize unrelated
            // Reflection snapshots merely to preview a single Tool.
            for (GrpcMcpToolProvider.Binding binding :
                    grpcTools.findForPreview(name, principal, scope == null ? null : scope.grpcServiceIds())) {
                GrpcServiceRecord service = binding.service();
                if (!PermissionPolicy.can(
                        principal, "tools.preview", service.visibility(), service.teamId(), service.ownerId()))
                    continue;
                ObjectNode definition = grpcTools.toolJson(binding);
                matches.add(new PreviewTarget("grpc", null, definition.path("inputSchema"), null, service.teamId()));
            }
        }
        return List.copyOf(matches);
    }

    private record PreviewTarget(
            String kind, String gatewayName, JsonNode inputSchema, JsonNode annotations, String teamId) {}

    private static ObjectNode arguments(GatewayRequest request) throws IOException {
        byte[] bytes = request.body();
        if (bytes.length == 0) return JSON.createObjectNode();
        if (bytes.length > MAX_PREVIEW_BODY_BYTES) {
            throw new IllegalArgumentException("Tool preview body exceeds size limit");
        }
        List<String> types = request.headerValues("content-type");
        if (types.size() != 1 || !isJsonContentType(types.getFirst())) {
            throw new IllegalArgumentException("Tool preview requires application/json");
        }
        try (Reader utf8 = new InputStreamReader(
                new ByteArrayInputStream(bytes),
                StandardCharsets.UTF_8
                        .newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT))) {
            JsonNode parsed = STRICT_REQUEST.readValue(utf8);
            if (!(parsed instanceof ObjectNode object)) {
                throw new IllegalArgumentException("Tool preview must be a JSON object");
            }
            JsonNode value = object.get("arguments");
            if (value == null || value.isNull()) return JSON.createObjectNode();
            if (!(value instanceof ObjectNode args)) {
                throw new IllegalArgumentException("arguments must be a JSON object");
            }
            // Enforce structural bounds before making another potentially large copy.
            ToolPreviewOutputBudget.check(args);
            return args.deepCopy();
        } catch (tools.jackson.core.JacksonException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolPreviewApi.java:464", invalid);
            throw new IOException("Invalid Tool preview JSON", invalid);
        }
    }

    private static boolean isJsonContentType(String raw) {
        String[] parts = raw.toLowerCase(Locale.ROOT).split(";", -1);
        if (!"application/json".equals(parts[0].trim())) return false;
        if (parts.length == 1) return true;
        return parts.length == 2 && "charset=utf-8".equals(parts[1].trim().replace(" ", ""));
    }

    private static GatewayResponse unauthorized() {
        GatewayResponse base = error(401, "Authentication required");
        Map<String, String> headers = new LinkedHashMap<>(base.headers());
        headers.put("www-authenticate", "Bearer");
        return base.withHeaders(headers);
    }

    private static GatewayResponse error(int status, String message) {
        return GatewayResponse.json(
                        status, JSON.createObjectNode().put("detail", message).toString())
                .withNoStore();
    }
}
