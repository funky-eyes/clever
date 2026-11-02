package icu.funkye.clever.localcatalog;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.AccessPolicy;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcpapps.McpAppsMetadataNormalizer;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.plugins.PluginExecutionException;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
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

/**
 * Opt-in local and federated-catalog Tool Preview. No HTTP client, Tool executor,
 * OAuth token provider or Tool plugin pipeline is accessible: preview cannot dispatch.
 * Only the persisted federated catalog is read; preview_safe hooks are not supported.
 */
public final class LocalToolPreviewApi {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectReader STRICT_REQUEST = JSON.readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private static final BoundedJsonSchemaValidator VALIDATOR = new BoundedJsonSchemaValidator();
    private static final int MAX_PREVIEW_BODY_BYTES = 8 * 1024 * 1024;
    private static final List<String> ANNOTATION_HINTS = List.of(
            "readOnlyHint", "destructiveHint", "idempotentHint", "openWorldHint");

    private final LocalCatalogStore catalog;
    private final RegistryStore registry;
    private final ServerStore servers;
    private final AuthService auth;
    private final McpAppsPolicy mcpApps;
    private final boolean enabled;
    private final PluginPipeline plugins;

    /** Local-only compatibility constructor for existing users and tests. */
    public LocalToolPreviewApi(LocalCatalogStore catalog, AuthService auth, boolean enabled) {
        this(catalog, null, null, auth, new McpAppsPolicy(false), enabled);
    }

    /** Preserve unscoped preview construction for existing callers. */
    public LocalToolPreviewApi(LocalCatalogStore catalog, RegistryStore registry,
                               AuthService auth, McpAppsPolicy mcpApps, boolean enabled) {
        this(catalog, registry, null, auth, mcpApps, enabled);
    }

    public LocalToolPreviewApi(LocalCatalogStore catalog, RegistryStore registry, ServerStore servers,
                               AuthService auth, McpAppsPolicy mcpApps, boolean enabled) {
        this(catalog, registry, servers, auth, mcpApps, enabled, PluginPipeline.disabled());
    }

    public LocalToolPreviewApi(LocalCatalogStore catalog, RegistryStore registry, ServerStore servers,
                               AuthService auth, McpAppsPolicy mcpApps, boolean enabled, PluginPipeline plugins) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.registry = registry;
        this.servers = servers;
        this.auth = Objects.requireNonNull(auth, "auth");
        this.mcpApps = Objects.requireNonNull(mcpApps, "mcpApps");
        this.enabled = enabled;
        this.plugins = Objects.requireNonNull(plugins, "plugins");
    }

    /** Clever-specific setting takes precedence over the ContextForge alias; default is disabled. */
    public static LocalToolPreviewApi fromSystem(LocalCatalogStore catalog, AuthService auth) {
        return fromSystem(catalog, null, null, auth, new McpAppsPolicy(false));
    }

    public static LocalToolPreviewApi fromSystem(LocalCatalogStore catalog, RegistryStore registry,
                                                 AuthService auth, McpAppsPolicy mcpApps) {
        return fromSystem(catalog, registry, null, auth, mcpApps);
    }

    public static LocalToolPreviewApi fromSystem(LocalCatalogStore catalog, RegistryStore registry,
                                                 ServerStore servers, AuthService auth, McpAppsPolicy mcpApps) {
        return fromSystem(catalog, registry, servers, auth, mcpApps, PluginPipeline.disabled());
    }

    public static LocalToolPreviewApi fromSystem(LocalCatalogStore catalog, RegistryStore registry,
                                                 ServerStore servers, AuthService auth, McpAppsPolicy mcpApps,
                                                 PluginPipeline plugins) {
        String raw = System.getenv("CLEVER_TOOL_PREVIEW_ENABLED");
        if (raw == null || raw.isBlank()) raw = System.getenv("MCPGATEWAY_TOOL_PREVIEW_ENABLED");
        return new LocalToolPreviewApi(catalog, registry, servers, auth, mcpApps,
                "true".equalsIgnoreCase(raw), plugins);
    }

    public void register(Router router) {
        if (!enabled) return; // no registered route means HTTP 404
        router.post("/tools/preview/{name}", this::preview);
        router.post("/v1/tools/preview/{name}", this::preview);
        if (servers != null) {
            router.post("/servers/{id}/tools/preview/{name}", this::preview);
            router.post("/v1/servers/{id}/tools/preview/{name}", this::preview);
        }
    }

    private GatewayResponse preview(GatewayRequest request) {
        final Principal principal;
        try {
            principal = auth.authenticate(request);
        } catch (AuthenticationException invalid) {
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
                if (scope == null || !scope.enabled()
                        || !AccessPolicy.canSee(principal, scope.visibility(), scope.teamId(), scope.ownerId())
                        || !workloadAllowsServer(principal, scope.id())) {
                    return error(404, "Server not found");
                }
                if (!PermissionPolicy.can(principal, "servers.use",
                        scope.visibility(), scope.teamId(), scope.ownerId())) {
                    return error(403, "Missing permission for Server scope");
                }
            }
            String name = request.pathParam("name");
            if (name == null || name.isBlank()) return error(404, "Tool not found");
            List<PreviewTarget> candidates = resolve(name, principal, scope);
            if (candidates.isEmpty()) return error(404, "Tool not found");
            // Do not silently prefer local over remote or one Gateway over another.
            // Exact tool name ambiguity is the same hazard as live tools/call.
            if (candidates.size() != 1) return error(409, "Ambiguous Tool");

            PreviewTarget tool = candidates.getFirst();
            ObjectNode suppliedArguments = arguments(request);
            String activeTeamId = scope != null && scope.teamId() != null && !scope.teamId().isBlank()
                    ? scope.teamId() : tool.teamId();
            PluginPipeline.ToolPreviewResult preview = plugins.previewTool(
                    name, suppliedArguments, principal, scope == null ? null : scope.id(), "model", activeTeamId);
            JsonNode effectiveArguments = preview.arguments();
            JsonNode inputSchema = tool.inputSchema() == null
                    ? JSON.createObjectNode().put("type", "object") : tool.inputSchema();
            // Preview plugins cannot bypass the registered Tool's schema.
            BoundedJsonSchemaValidator.Validation result = VALIDATOR.validate(inputSchema, effectiveArguments);
            ObjectNode response = JSON.createObjectNode();
            response.put("validated", result.valid());
            response.set("resolved_arguments", effectiveArguments.deepCopy());
            ObjectNode target = response.putObject("target");
            target.put("kind", tool.kind());
            // Display only the name of a Gateway the caller may preview, not
            // its URL, headers, OAuth configuration or other credentials.
            if (tool.gatewayName() == null) target.putNull("gateway_name");
            else target.put("gateway_name", tool.gatewayName());
            ObjectNode annotations = response.putObject("annotations");
            for (String hint : ANNOTATION_HINTS) {
                JsonNode value = tool.annotations() == null ? null : tool.annotations().get(hint);
                if (value != null && value.isBoolean()) annotations.put(hint, value.booleanValue());
                else annotations.putNull(hint);
            }
            ArrayNode hookNames = response.putArray("pre_hooks_run");
            for (String hook : preview.preHooksRun()) hookNames.add(hook);
            ArrayNode warnings = response.putArray("warnings");
            if (!result.valid()) {
                if (result.violations().isEmpty()) {
                    warnings.addObject().put("code", "invalid_arguments");
                } else {
                    for (BoundedJsonSchemaValidator.Violation violation :
                            result.violations().stream().limit(16).toList()) {
                        // Expose schema locations and keywords, not user values.
                        warnings.addObject().put("code", "invalid_arguments")
                                .put("path", violation.path()).put("keyword", violation.keyword());
                    }
                }
            }
            return GatewayResponse.json(200, response.toString()).withNoStore();
        } catch (IllegalArgumentException | IOException invalid) {
            return error(400, "Invalid Tool preview request");
        } catch (PluginExecutionException denied) {
            return denied.kind() == PluginExecutionException.Kind.DENIED
                    ? error(403, "Tool preview blocked by plugin policy")
                    : error(503, "Tool preview plugin policy unavailable");
        } catch (Exception unavailable) {
            return error(500, "Tool preview unavailable");
        }
    }

    static boolean workloadAllowsServer(Principal principal, String serverId) {
        return principal.workloadIdentity() == null || principal.workloadIdentity().allowsServer(serverId);
    }

    private List<PreviewTarget> resolve(String name, Principal principal, ServerRecord scope) throws Exception {
        List<PreviewTarget> matches = new ArrayList<>();
        LocalToolRecord local = catalog.findToolByName(name).orElse(null);
        if (local != null && local.enabled()
                && (scope == null || scope.toolIds().contains(local.id()))
                && PermissionPolicy.can(principal, "tools.preview",
                        local.visibility(), local.teamId(), local.ownerId())
                && (!mcpApps.enabled() || mcpApps.modelVisible(local.extensionMetadata()))) {
            matches.add(new PreviewTarget("local", null, local.inputSchema(), local.annotations(), local.teamId()));
        }

        if (registry != null) {
            // Read only persisted registrations; no server/discover or tools/list
            // request is allowed during preview. Both the Tool and its Gateway
            // must be enabled and authorized for this exact caller.
            Map<String, GatewayRecord> authorizedGateways = new LinkedHashMap<>();
            for (GatewayRecord gateway : registry.listGateways()) {
                if (gateway.enabled() && PermissionPolicy.can(principal, "tools.preview",
                        gateway.visibility(), gateway.teamId(), gateway.ownerId())) {
                    authorizedGateways.put(gateway.id(), gateway);
                }
            }
            for (ToolRecord remote : registry.findToolsByName(name)) {
                GatewayRecord gateway = authorizedGateways.get(remote.gatewayId());
                if (!remote.enabled() || gateway == null
                        || (scope != null && !scope.toolIds().contains(remote.id()))
                        || !PermissionPolicy.can(principal, "tools.preview",
                                remote.visibility(), remote.teamId(), remote.ownerId())) continue;
                JsonNode descriptorExtension = remote.descriptor() != null && remote.descriptor().isObject()
                        ? remote.descriptor().get("extensionMetadata") : null;
                if (mcpApps.enabled() && !mcpApps.modelVisible(
                        McpAppsMetadataNormalizer.normalize(descriptorExtension, remote.meta()))) continue;
                matches.add(new PreviewTarget("federated", gateway.name(),
                        remote.inputSchema(), remote.annotations(), remote.teamId()));
            }
        }
        return List.copyOf(matches);
    }

    private record PreviewTarget(String kind, String gatewayName, JsonNode inputSchema,
                                 JsonNode annotations, String teamId) {}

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
        try (Reader utf8 = new InputStreamReader(new ByteArrayInputStream(bytes),
                StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT))) {
            JsonNode parsed = STRICT_REQUEST.readValue(utf8);
            if (!(parsed instanceof ObjectNode object)) {
                throw new IllegalArgumentException("Tool preview must be a JSON object");
            }
            JsonNode value = object.get("arguments");
            if (value == null) return JSON.createObjectNode();
            if (!(value instanceof ObjectNode args)) {
                throw new IllegalArgumentException("arguments must be a JSON object");
            }
            return args.deepCopy();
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
        return GatewayResponse.json(status,
                JSON.createObjectNode().put("error", message).toString()).withNoStore();
    }
}
