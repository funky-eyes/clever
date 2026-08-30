from pathlib import Path

def read(path): return Path(path).read_text()
def write(path, content):
    p=Path(path); p.parent.mkdir(parents=True, exist_ok=True); p.write_text(content)
def replace(path, old, new):
    s=read(path)
    if s.count(old)!=1: raise SystemExit(f'anchor mismatch {path}: {s.count(old)} for {old[:100]!r}')
    write(path,s.replace(old,new))

# Request-aware capabilities without breaking simple service implementations.
replace('core/src/main/java/icu/funkye/clever/mcp/McpGatewayService.java',
'''    ObjectNode capabilities();
    ArrayNode listTools(GatewayRequest request) throws Exception;''',
'''    ObjectNode capabilities();
    default ObjectNode capabilities(GatewayRequest request) { return capabilities(); }
    ArrayNode listTools(GatewayRequest request) throws Exception;''')

replace('core/src/main/java/icu/funkye/clever/mcp/McpGatewayHandler.java',
'''                case "server/discover" -> discover(envelope.id());''',
'''                case "server/discover" -> discover(envelope.id(), request);''')
replace('core/src/main/java/icu/funkye/clever/mcp/McpGatewayHandler.java',
'''    private ObjectNode discover(JsonNode id) {
        ObjectNode response = rpcResult(id);
        ObjectNode result = (ObjectNode) response.get("result");
        result.putArray("supportedVersions").add(PROTOCOL_VERSION);
        result.set("capabilities", service.capabilities());''',
'''    private ObjectNode discover(JsonNode id, GatewayRequest request) {
        ObjectNode response = rpcResult(id);
        ObjectNode result = (ObjectNode) response.get("result");
        result.putArray("supportedVersions").add(PROTOCOL_VERSION);
        result.set("capabilities", service.capabilities(request));''')

# Registry gets one policy object and one shared audience-aware execution path.
p='core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java'
s=read(p)
s=s.replace('import icu.funkye.clever.mcpapps.McpAppsMetadataNormalizer;\n',
'''import icu.funkye.clever.mcpapps.McpAppsMetadataNormalizer;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
''')
s=s.replace('    private final GrpcMcpToolProvider grpcTools;\n',
'''    private final GrpcMcpToolProvider grpcTools;
    private final McpAppsPolicy mcpApps;
''')
# Final constructor remains compatibility entrypoint.
old='''    public RegistryMcpGatewayService(RegistryStore store, McpUpstreamClient upstream, TaskStore taskStore,
                                     ServerStore serverStore, ServerRecord serverScope,
                                     LocalCatalogStore localCatalog, LocalToolExecutor localToolExecutor,
                                     A2AAgentStore a2aAgents, A2AExecutor a2aExecutor,
                                     PlatformRuntimeMetrics metrics, GrpcMcpToolProvider grpcTools) {
        this.store = store;
        this.upstream = upstream;
        this.tasks = new TaskProxyService(store, taskStore, upstream, serverStore, metrics);
        this.tasksAvailable = taskStore.available();
        this.serverScope = serverScope;
        this.localCatalog = localCatalog;
        this.localToolExecutor = localToolExecutor;
        this.a2aAgents = a2aAgents;
        this.a2aExecutor = a2aExecutor;
        this.grpcTools = grpcTools;
    }
'''
new='''    public RegistryMcpGatewayService(RegistryStore store, McpUpstreamClient upstream, TaskStore taskStore,
                                     ServerStore serverStore, ServerRecord serverScope,
                                     LocalCatalogStore localCatalog, LocalToolExecutor localToolExecutor,
                                     A2AAgentStore a2aAgents, A2AExecutor a2aExecutor,
                                     PlatformRuntimeMetrics metrics, GrpcMcpToolProvider grpcTools) {
        this(store, upstream, taskStore, serverStore, serverScope, localCatalog, localToolExecutor,
                a2aAgents, a2aExecutor, metrics, grpcTools, new McpAppsPolicy(false));
    }

    public RegistryMcpGatewayService(RegistryStore store, McpUpstreamClient upstream, TaskStore taskStore,
                                     ServerStore serverStore, ServerRecord serverScope,
                                     LocalCatalogStore localCatalog, LocalToolExecutor localToolExecutor,
                                     A2AAgentStore a2aAgents, A2AExecutor a2aExecutor,
                                     PlatformRuntimeMetrics metrics, GrpcMcpToolProvider grpcTools,
                                     McpAppsPolicy mcpApps) {
        this.store = store;
        this.upstream = upstream;
        this.tasks = new TaskProxyService(store, taskStore, upstream, serverStore, metrics);
        this.tasksAvailable = taskStore.available();
        this.serverScope = serverScope;
        this.localCatalog = localCatalog;
        this.localToolExecutor = localToolExecutor;
        this.a2aAgents = a2aAgents;
        this.a2aExecutor = a2aExecutor;
        this.grpcTools = grpcTools;
        this.mcpApps = java.util.Objects.requireNonNull(mcpApps, "mcpApps");
    }
'''
if s.count(old)!=1: raise SystemExit('registry final constructor anchor')
s=s.replace(old,new)
# Add request-aware app capability, merging extension map rather than replacing tasks.
anchor='''    @Override
    public ArrayNode listTools(GatewayRequest request) throws Exception {'''
insert='''    @Override
    public ObjectNode capabilities(GatewayRequest request) {
        ObjectNode capabilities = capabilities();
        Principal principal = request == null ? null : request.principal();
        if (mcpApps.enabled() && principal != null && principal.authenticated()
                && principal.hasPermission("resources.read")) {
            capabilities.withObject("extensions").set(McpAppsPolicy.EXTENSION_ID, mcpApps.capability());
        }
        return capabilities;
    }

'''+anchor
if s.count(anchor)!=1: raise SystemExit('listTools anchor')
s=s.replace(anchor,insert)
# List filtering for federated/local only; A2A/gRPC have no Apps audience and remain model-facing.
s=s.replace('''            ObjectNode node = toolJson(tool);
            if (McpHeaderCodec.validToolDefinition(node)) result.add(node);''',
'''            ObjectNode node = toolJson(tool);
            if (!modelVisible(node.path("extensionMetadata"))) continue;
            if (McpHeaderCodec.validToolDefinition(node)) result.add(node);''',1)
s=s.replace('''                ObjectNode node = toolJson(tool);
                if (McpHeaderCodec.validToolDefinition(node)) result.add(node);''',
'''                ObjectNode node = toolJson(tool);
                if (!modelVisible(node.path("extensionMetadata"))) continue;
                if (McpHeaderCodec.validToolDefinition(node)) result.add(node);''',1)
# Refactor callTool to common audience.
old='''    @Override
    public JsonNode callTool(String name, JsonNode params, GatewayRequest request) throws Exception {
        requirePermission(request.principal(), "tools.execute");'''
new='''    @Override
    public JsonNode callTool(String name, JsonNode params, GatewayRequest request) throws Exception {
        return callToolForAudience(name, params, request, ToolAudience.MODEL);
    }

    /** AppBridge entrypoint: identical routing/execution semantics, but only app-visible tools are callable. */
    public JsonNode callAppTool(String name, JsonNode params, GatewayRequest request) throws Exception {
        if (!mcpApps.enabled()) throw new McpServiceException(-32601, "MCP Apps support is disabled");
        return callToolForAudience(name, params, request, ToolAudience.APP);
    }

    private JsonNode callToolForAudience(String name, JsonNode params, GatewayRequest request, ToolAudience audience)
            throws Exception {
        requirePermission(request.principal(), "tools.execute");'''
if s.count(old)!=1: raise SystemExit('callTool anchor')
s=s.replace(old,new)
# Apply audience filters to federated and local streams before exact-one resolution.
s=s.replace('''.filter(value -> PermissionPolicy.can(request.principal(), "tools.execute", value.visibility(), value.teamId(), value.ownerId()))
                .toList();''',
'''.filter(value -> PermissionPolicy.can(request.principal(), "tools.execute", value.visibility(), value.teamId(), value.ownerId()))
                .filter(value -> audienceVisible(audience, McpAppsMetadataNormalizer.normalize(null, value.meta())))
                .toList();''',1)
s=s.replace('''.filter(value -> PermissionPolicy.can(request.principal(), "tools.execute", value.visibility(), value.teamId(), value.ownerId()));''',
'''.filter(value -> PermissionPolicy.can(request.principal(), "tools.execute", value.visibility(), value.teamId(), value.ownerId()))
                .filter(value -> audienceVisible(audience, value.extensionMetadata()));''',1)
# A2A/gRPC are model-only until they explicitly carry extension metadata.
s=s.replace('''        Optional<A2AAgentRecord> a2a = Optional.empty();
        if (a2aAgents != null && name != null && name.startsWith("a2a_") && request.principal().hasPermission("a2a.invoke")) {''',
'''        Optional<A2AAgentRecord> a2a = Optional.empty();
        if (audience == ToolAudience.MODEL && a2aAgents != null && name != null && name.startsWith("a2a_")
                && request.principal().hasPermission("a2a.invoke")) {''')
s=s.replace('''        Optional<GrpcMcpToolProvider.Binding> grpc = grpcTools == null
                ? Optional.empty() : grpcTools.findForInvoke(name, request.principal())''',
'''        Optional<GrpcMcpToolProvider.Binding> grpc = audience != ToolAudience.MODEL || grpcTools == null
                ? Optional.empty() : grpcTools.findForInvoke(name, request.principal())''')
# helper methods near requireTasksAvailable.
anchor='''    private void requireTasksAvailable() {'''
helpers='''    private boolean modelVisible(JsonNode extensionMetadata) {
        return !mcpApps.enabled() || mcpApps.modelVisible(extensionMetadata);
    }

    private boolean audienceVisible(ToolAudience audience, JsonNode extensionMetadata) {
        return switch (audience) {
            case MODEL -> modelVisible(extensionMetadata);
            case APP -> mcpApps.enabled() && mcpApps.appVisible(extensionMetadata);
        };
    }

'''+anchor
if s.count(anchor)!=1: raise SystemExit('tasks helper anchor')
s=s.replace(anchor,helpers)
s=s.replace('''    private enum EntityKind { TOOL, RESOURCE, PROMPT, A2A, GRPC }
}''',
'''    private enum ToolAudience { MODEL, APP }
    private enum EntityKind { TOOL, RESOURCE, PROMPT, A2A, GRPC }
}''')
write(p,s)

# Local catalog CRUD accepts, validates and returns canonical extensionMetadata.
p='core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java'
s=read(p)
s=s.replace('import icu.funkye.clever.registry.Visibility;\n',
'''import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
''')
s=s.replace('''    private final OpenApiSchemaCompatibilityService openApiSchemas;
''','''    private final OpenApiSchemaCompatibilityService openApiSchemas;
    private final McpAppsPolicy mcpApps;
''')
old='''    public LocalCatalogManagementApi(LocalCatalogStore catalog, ServerStore servers, AuthService auth,
                                     IdentityStore identities, RegistryChangePublisher changes, AuditTrailService audit,
                                     OpenApiSchemaCompatibilityService openApiSchemas) {
        this.catalog = catalog;
        this.servers = servers;
        this.auth = auth;
        this.identities = identities;
        this.changes = changes;
        this.audit = audit;
        this.openApiSchemas = openApiSchemas;
    }
'''
new='''    public LocalCatalogManagementApi(LocalCatalogStore catalog, ServerStore servers, AuthService auth,
                                     IdentityStore identities, RegistryChangePublisher changes, AuditTrailService audit,
                                     OpenApiSchemaCompatibilityService openApiSchemas) {
        this(catalog, servers, auth, identities, changes, audit, openApiSchemas, new McpAppsPolicy(false));
    }

    public LocalCatalogManagementApi(LocalCatalogStore catalog, ServerStore servers, AuthService auth,
                                     IdentityStore identities, RegistryChangePublisher changes, AuditTrailService audit,
                                     OpenApiSchemaCompatibilityService openApiSchemas, McpAppsPolicy mcpApps) {
        this.catalog = catalog;
        this.servers = servers;
        this.auth = auth;
        this.identities = identities;
        this.changes = changes;
        this.audit = audit;
        this.openApiSchemas = openApiSchemas;
        this.mcpApps = java.util.Objects.requireNonNull(mcpApps, "mcpApps");
    }
'''
if s.count(old)!=1: raise SystemExit('local constructor anchor')
s=s.replace(old,new)
# create tool metadata after URL parsing.
s=s.replace('''        String url = requiredText(body, "url");
        String baseUrl = nullableText(body, "base_url");''',
'''        String url = requiredText(body, "url");
        JsonNode extensionMetadata = objectOrNull(first(body, "extensionMetadata", "extension_metadata"));
        mcpApps.validateToolExtensionMetadata(extensionMetadata);
        String baseUrl = nullableText(body, "base_url");''',1)
s=s.replace('''                objectOrEmpty(first(body, "headers")), objectOrDefault(first(body, "input_schema", "inputSchema"), defaultInputSchema()),
                copyOrNull(first(body, "output_schema", "outputSchema")), copyOrNull(body.get("annotations")),
                nullableText(body, "jsonpath_filter"),''',
'''                objectOrEmpty(first(body, "headers")), objectOrDefault(first(body, "input_schema", "inputSchema"), defaultInputSchema()),
                copyOrNull(first(body, "output_schema", "outputSchema")), copyOrNull(body.get("annotations")),
                extensionMetadata, nullableText(body, "jsonpath_filter"),''',1)
# update tool extension field.
s=s.replace('''        String url = body.has("url") ? requiredText(body, "url") : existing.url();
        String baseUrl = body.has("base_url") ? nullableText(body, "base_url") : existing.baseUrl();''',
'''        String url = body.has("url") ? requiredText(body, "url") : existing.url();
        JsonNode extensionMetadata = hasAny(body, "extensionMetadata", "extension_metadata")
                ? objectOrNull(first(body, "extensionMetadata", "extension_metadata")) : existing.extensionMetadata();
        mcpApps.validateToolExtensionMetadata(extensionMetadata);
        String baseUrl = body.has("base_url") ? nullableText(body, "base_url") : existing.baseUrl();''',1)
s=s.replace('''                hasAny(body, "output_schema", "outputSchema") ? copyOrNull(first(body, "output_schema", "outputSchema")) : existing.outputSchema(),
                body.has("annotations") ? copyOrNull(body.get("annotations")) : existing.annotations(),
                body.has("jsonpath_filter") ?''',
'''                hasAny(body, "output_schema", "outputSchema") ? copyOrNull(first(body, "output_schema", "outputSchema")) : existing.outputSchema(),
                body.has("annotations") ? copyOrNull(body.get("annotations")) : existing.annotations(),
                extensionMetadata,
                body.has("jsonpath_filter") ?''',1)
# create resource canonical constructor.
s=s.replace('''        Scope scope = createScope(request.principal(), body, "resources.create");
        long now = System.currentTimeMillis();
        LocalResourceRecord created = catalog.createResource(new LocalResourceRecord(UUID.randomUUID().toString(), uri,
                requiredText(body, "name"), nullableText(body, "description"), firstText(body, "mime_type", "mimeType"),
                nullableText(body, "content"), arrayOrEmpty(body.get("tags")), bool(body, "enabled", bool(body, "is_active", true)),''',
'''        Scope scope = createScope(request.principal(), body, "resources.create");
        long now = System.currentTimeMillis();
        String mimeType = firstText(body, "mime_type", "mimeType");
        JsonNode extensionMetadata = objectOrNull(first(body, "extensionMetadata", "extension_metadata"));
        mcpApps.validateUiResource(uri, mimeType, extensionMetadata);
        LocalResourceRecord created = catalog.createResource(new LocalResourceRecord(UUID.randomUUID().toString(), uri,
                requiredText(body, "name"), nullableText(body, "description"), mimeType,
                nullableText(body, "content"), extensionMetadata, arrayOrEmpty(body.get("tags")), bool(body, "enabled", bool(body, "is_active", true)),''',1)
# update resource.
s=s.replace('''        String uri = body.has("uri") ? requiredText(body, "uri") : existing.uri();
        Optional<LocalResourceRecord> conflict = catalog.findResourceByUri(uri);''',
'''        String uri = body.has("uri") ? requiredText(body, "uri") : existing.uri();
        String mimeType = hasAny(body, "mime_type", "mimeType") ? firstText(body, "mime_type", "mimeType") : existing.mimeType();
        JsonNode extensionMetadata = hasAny(body, "extensionMetadata", "extension_metadata")
                ? objectOrNull(first(body, "extensionMetadata", "extension_metadata")) : existing.extensionMetadata();
        mcpApps.validateUiResource(uri, mimeType, extensionMetadata);
        Optional<LocalResourceRecord> conflict = catalog.findResourceByUri(uri);''',1)
s=s.replace('''                body.has("description") ? nullableText(body, "description") : existing.description(),
                hasAny(body, "mime_type", "mimeType") ? firstText(body, "mime_type", "mimeType") : existing.mimeType(),
                body.has("content") ? nullableText(body, "content") : existing.content(),
                body.has("tags") ?''',
'''                body.has("description") ? nullableText(body, "description") : existing.description(),
                mimeType,
                body.has("content") ? nullableText(body, "content") : existing.content(),
                extensionMetadata,
                body.has("tags") ?''',1)
# JSON output.
s=s.replace('''        if (value.annotations() != null) node.set("annotations", value.annotations()); nullable(node, "jsonpath_filter", value.jsonPathFilter());''',
'''        if (value.annotations() != null) node.set("annotations", value.annotations());
        if (value.extensionMetadata() != null) node.set("extensionMetadata", value.extensionMetadata());
        nullable(node, "jsonpath_filter", value.jsonPathFilter());''',1)
s=s.replace('''        nullable(node, "name", value.name()); nullable(node, "description", value.description()); nullable(node, "mimeType", value.mimeType());
        if (revealContent) nullable(node, "content", value.content());''',
'''        nullable(node, "name", value.name()); nullable(node, "description", value.description()); nullable(node, "mimeType", value.mimeType());
        if (value.extensionMetadata() != null) node.set("extensionMetadata", value.extensionMetadata());
        if (revealContent) nullable(node, "content", value.content());''',1)
write(p,s)

# Application constructs one shared policy object and passes it to all MCP Apps-aware surfaces.
p='core/src/main/java/icu/funkye/clever/CleverApplication.java'; s=read(p)
s=s.replace('import icu.funkye.clever.mcpapps.McpAppsSettings;\n',
'''import icu.funkye.clever.mcpapps.McpAppsSettings;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
''')
s=s.replace('''        McpAppsSettings mcpAppsSettings = McpAppsSettings.fromSystem();
        AppBridgeSessionCleanupService appBridgeCleanup = new AppBridgeSessionCleanupService(''',
'''        McpAppsSettings mcpAppsSettings = McpAppsSettings.fromSystem();
        McpAppsPolicy mcpAppsPolicy = new McpAppsPolicy(mcpAppsSettings.enabled());
        AppBridgeSessionCleanupService appBridgeCleanup = new AppBridgeSessionCleanupService(''')
s=s.replace('''                        localToolExecutor, a2aAgents, a2aExecutor, platformMetrics, grpcTools), auth,''',
'''                        localToolExecutor, a2aAgents, a2aExecutor, platformMetrics, grpcTools, mcpAppsPolicy), auth,''',1)
s=s.replace('''            new LocalCatalogManagementApi(localCatalog, serverStore, auth, identities, registryChanges, audit,
                    new OpenApiSchemaCompatibilityService(config)).register(router);''',
'''            new LocalCatalogManagementApi(localCatalog, serverStore, auth, identities, registryChanges, audit,
                    new OpenApiSchemaCompatibilityService(config), mcpAppsPolicy).register(router);''')
write(p,s)

# Virtual server passes shared policy through; all old ctors stay compatible with disabled policy.
p='core/src/main/java/icu/funkye/clever/servers/VirtualServerMcpHandler.java'; s=read(p)
s=s.replace('import icu.funkye.clever.mcp.McpGatewayHandler;\n',
'''import icu.funkye.clever.mcp.McpGatewayHandler;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
''')
s=s.replace('    private final GrpcMcpToolProvider grpcTools;\n','''    private final GrpcMcpToolProvider grpcTools;
    private final McpAppsPolicy mcpApps;
''')
old='''    public VirtualServerMcpHandler(ServerStore servers, RegistryStore registry, McpUpstreamClient upstream,
                                   TaskStore tasks, AuthService auth, boolean authRequired,
                                   SubscriptionService subscriptions, LocalCatalogStore localCatalog,
                                   LocalToolExecutor localToolExecutor, A2AAgentStore a2aAgents, A2AExecutor a2aExecutor,
                                   PlatformRuntimeMetrics metrics, GrpcMcpToolProvider grpcTools) {
        this.servers = servers;'''
new='''    public VirtualServerMcpHandler(ServerStore servers, RegistryStore registry, McpUpstreamClient upstream,
                                   TaskStore tasks, AuthService auth, boolean authRequired,
                                   SubscriptionService subscriptions, LocalCatalogStore localCatalog,
                                   LocalToolExecutor localToolExecutor, A2AAgentStore a2aAgents, A2AExecutor a2aExecutor,
                                   PlatformRuntimeMetrics metrics, GrpcMcpToolProvider grpcTools) {
        this(servers, registry, upstream, tasks, auth, authRequired, subscriptions, localCatalog, localToolExecutor,
                a2aAgents, a2aExecutor, metrics, grpcTools, new McpAppsPolicy(false));
    }

    public VirtualServerMcpHandler(ServerStore servers, RegistryStore registry, McpUpstreamClient upstream,
                                   TaskStore tasks, AuthService auth, boolean authRequired,
                                   SubscriptionService subscriptions, LocalCatalogStore localCatalog,
                                   LocalToolExecutor localToolExecutor, A2AAgentStore a2aAgents, A2AExecutor a2aExecutor,
                                   PlatformRuntimeMetrics metrics, GrpcMcpToolProvider grpcTools, McpAppsPolicy mcpApps) {
        this.servers = servers;'''
if s.count(old)!=1: raise SystemExit('virtual ctor anchor')
s=s.replace(old,new)
s=s.replace('''        this.grpcTools = grpcTools;
    }''','''        this.grpcTools = grpcTools;
        this.mcpApps = java.util.Objects.requireNonNull(mcpApps, "mcpApps");
    }''',1)
s=s.replace('''                        a2aAgents, a2aExecutor, metrics, grpcTools),''',
'''                        a2aAgents, a2aExecutor, metrics, grpcTools, mcpApps),''')
write(p,s)
# Application virtual constructor gets policy.
p='core/src/main/java/icu/funkye/clever/CleverApplication.java'; s=read(p)
s=s.replace('''                localToolExecutor, a2aAgents, a2aExecutor, platformMetrics, grpcTools));''',
'''                localToolExecutor, a2aAgents, a2aExecutor, platformMetrics, grpcTools, mcpAppsPolicy));''',1)
write(p,s)

# Focused audience/capability test with fake registry/local store; avoids network.
write('core/src/test/java/icu/funkye/clever/mcp/McpAppsAudienceIntegrationTest.java', r'''package icu.funkye.clever.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.localcatalog.LocalCatalogStore;
import icu.funkye.clever.localcatalog.LocalPromptRecord;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.localcatalog.LocalToolRecord;
import icu.funkye.clever.localcatalog.LocalToolExecutor;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.registry.*;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskStore;
import java.net.InetSocketAddress;
import java.util.*;
import org.junit.jupiter.api.Test;

class McpAppsAudienceIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void appOnlyFederatedToolIsHiddenAndCannotBeInvokedByTheModelPath() throws Exception {
        ObjectNode meta = (ObjectNode) JSON.readTree("""
                {"ui":{"audience":["app"],"resourceUri":"ui://widgets/helper"}}
                """);
        ToolRecord helper = new ToolRecord("t1", "g1", "helper", null,
                JSON.createObjectNode().put("type", "object"), null, null, meta, true,
                Visibility.PRIVATE, null, "bootstrap", 1, 1, 0);
        RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                new FixedRegistry(helper), null, disabledTasks(), null, null,
                null, null, null, null, null, null, new McpAppsPolicy(true));
        GatewayRequest request = request(Principal.bootstrap());
        assertThat(service.listTools(request)).isEmpty();
        ObjectNode params = JSON.createObjectNode().put("name", "helper");
        params.set("arguments", JSON.createObjectNode());
        assertThatThrownBy(() -> service.callTool("helper", params, request))
                .isInstanceOf(McpServiceException.class).hasMessageContaining("Unknown tool");
    }

    @Test
    void discoverCapabilityRequiresCurrentAuthenticatedResourcesPermission() {
        RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                new FixedRegistry(null), null, disabledTasks(), null, null,
                null, null, null, null, null, null, new McpAppsPolicy(true));
        ObjectNode authorized = service.capabilities(request(Principal.bootstrap()));
        assertThat(authorized.path("extensions").has(McpAppsPolicy.EXTENSION_ID)).isTrue();

        Principal anonymous = Principal.anonymous();
        assertThat(service.capabilities(request(anonymous)).path("extensions").has(McpAppsPolicy.EXTENSION_ID)).isFalse();
    }

    private static GatewayRequest request(Principal principal) {
        return new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0],
                new InetSocketAddress("127.0.0.1", 1234)).withPrincipal(principal);
    }

    private static TaskStore disabledTasks() {
        return new TaskStore() {
            @Override public boolean available() { return false; }
            @Override public TaskBinding create(TaskBinding value) { throw new UnsupportedOperationException(); }
            @Override public Optional<TaskBinding> get(String id) { return Optional.empty(); }
            @Override public boolean delete(String id) { return false; }
            @Override public boolean acquirePollLease(String id,String owner,long leaseUntil,long now){return false;}
            @Override public void updateRuntimeHints(String id,Long expiresAt,Long pollIntervalMs,long now){}
            @Override public void completePoll(String id,String owner,Long pollIntervalMs,Long nextPollAt,long now){}
            @Override public void failPoll(String id,String owner,Long nextPollAt,long now){}
            @Override public void updateStatusFingerprint(String id,String fingerprint,long now){}
        };
    }

    private static final class FixedRegistry implements RegistryStore {
        private final ToolRecord tool;
        FixedRegistry(ToolRecord tool) { this.tool=tool; }
        @Override public List<GatewayRecord> listGateways(){ return tool == null ? List.of() : List.of(new GatewayRecord("g1","g","http://example.test/mcp",true,null,null,null,null,null,null,Visibility.PRIVATE,null,"bootstrap",1,1,0)); }
        @Override public Optional<GatewayRecord> getGateway(String id){ return listGateways().stream().findFirst(); }
        @Override public GatewayRecord createGateway(GatewayRecord v){throw new UnsupportedOperationException();}
        @Override public GatewayRecord updateGateway(GatewayRecord v){throw new UnsupportedOperationException();}
        @Override public boolean deleteGateway(String id){return false;}
        @Override public void replaceSnapshot(String gatewayId,List<ToolRecord> tools,List<ResourceRecord> resources,List<PromptRecord> prompts){}
        @Override public List<ToolRecord> listTools(){return tool==null?List.of():List.of(tool);}
        @Override public List<ToolRecord> listTools(boolean includeInactive){return listTools();}
        @Override public Optional<ToolRecord> getTool(String id){return tool!=null&&tool.id().equals(id)?Optional.of(tool):Optional.empty();}
        @Override public List<ResourceRecord> listResources(){return List.of();}
        @Override public List<ResourceRecord> listResources(boolean includeInactive){return List.of();}
        @Override public Optional<ResourceRecord> getResource(String id){return Optional.empty();}
        @Override public List<PromptRecord> listPrompts(){return List.of();}
        @Override public List<PromptRecord> listPrompts(boolean includeInactive){return List.of();}
        @Override public Optional<PromptRecord> getPrompt(String id){return Optional.empty();}
        @Override public List<ToolRecord> findToolsByName(String name){return tool!=null&&tool.name().equals(name)?List.of(tool):List.of();}
        @Override public List<ResourceRecord> findResourcesByUri(String uri){return List.of();}
        @Override public List<PromptRecord> findPromptsByName(String name){return List.of();}
    }
}
''')

print('materialized MCP Apps catalog/audience layer')
