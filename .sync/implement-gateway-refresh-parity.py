from pathlib import Path

BASE = Path('.')


def read(path):
    return (BASE / path).read_text(encoding='utf-8')


def write(path, content):
    p = BASE / path
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(content, encoding='utf-8')


def replace_once(path, old, new):
    text = read(path)
    if text.count(old) != 1:
        raise SystemExit(f'expected exactly one anchor in {path}: {old[:120]!r}; count={text.count(old)}')
    write(path, text.replace(old, new, 1))


# GatewayRegistryService: retain the compatibility return type while exposing exact catalog deltas.
p = 'core/src/main/java/icu/funkye/clever/registry/GatewayRegistryService.java'
text = read(p)
old = '''    public GatewayRecord refresh(String gatewayId) throws Exception {
        return refresh(gatewayId, null);
    }

    /** Refreshes a Gateway catalog using the caller identity when upstream OAuth is user-scoped. */
    public GatewayRecord refresh(String gatewayId, icu.funkye.clever.routing.GatewayRequest inbound) throws Exception {
        GatewayRecord gateway = store.getGateway(gatewayId)
                .orElseThrow(() -> new IllegalArgumentException("Gateway not found: " + gatewayId));
        if (!gateway.enabled()) return gateway;
        if (requiresCallerScopedAuthentication(gateway) && inbound == null) return gateway;
'''
new = '''    public GatewayRecord refresh(String gatewayId) throws Exception {
        return refresh(gatewayId, null);
    }

    /** Compatibility return type for existing callers. */
    public GatewayRecord refresh(String gatewayId, icu.funkye.clever.routing.GatewayRequest inbound) throws Exception {
        return refreshCatalog(gatewayId, inbound).gateway();
    }

    /**
     * Refreshes a Gateway catalog using the caller identity when upstream OAuth is user-scoped and returns
     * deterministic add/update/remove deltas. Caller-scoped Gateways deliberately no-op without an inbound caller:
     * background jobs must never invent or reuse a user's identity.
     */
    public RefreshResult refreshCatalog(String gatewayId, icu.funkye.clever.routing.GatewayRequest inbound) throws Exception {
        GatewayRecord gateway = store.getGateway(gatewayId)
                .orElseThrow(() -> new IllegalArgumentException("Gateway not found: " + gatewayId));
        if (!gateway.enabled()) return RefreshResult.skipped(gateway);
        if (requiresCallerScopedAuthentication(gateway) && inbound == null) return RefreshResult.skipped(gateway);
'''
if text.count(old) != 1:
    raise SystemExit('GatewayRegistryService refresh anchor missing')
text = text.replace(old, new, 1)
old = '''        boolean toolsChanged = !sameTools(oldTools, tools);
        boolean resourcesChanged = !sameResources(oldResources, resources);
        boolean promptsChanged = !samePrompts(oldPrompts, prompts);
'''
new = '''        Delta toolDelta = delta(oldTools, tools, ToolRecord::id, GatewayRegistryService::sameToolRecord);
        Delta resourceDelta = delta(oldResources, resources, ResourceRecord::id, GatewayRegistryService::sameResourceRecord);
        Delta promptDelta = delta(oldPrompts, prompts, PromptRecord::id, GatewayRegistryService::samePromptRecord);
        boolean toolsChanged = toolDelta.changed();
        boolean resourcesChanged = resourceDelta.changed();
        boolean promptsChanged = promptDelta.changed();
'''
if text.count(old) != 1:
    raise SystemExit('GatewayRegistryService change flags anchor missing')
text = text.replace(old, new, 1)
old = '''        return refreshed;
    }

    /** Validates static egress/configuration boundaries without requiring an end-user credential. */
'''
new = '''        return new RefreshResult(refreshed, true,
                toolDelta.added(), toolDelta.updated(), toolDelta.removed(),
                resourceDelta.added(), resourceDelta.updated(), resourceDelta.removed(),
                promptDelta.added(), promptDelta.updated(), promptDelta.removed());
    }

    /** Validates static egress/configuration boundaries without requiring an end-user credential. */
'''
if text.count(old) != 1:
    raise SystemExit('GatewayRegistryService return anchor missing')
text = text.replace(old, new, 1)
insert_anchor = '''    private static void publishBestEffort(String kind, CheckedAction action) {
'''
helpers = '''    /** Exact catalog delta returned by manual refresh APIs. */
    public record RefreshResult(
            GatewayRecord gateway,
            boolean refreshed,
            int toolsAdded,
            int toolsUpdated,
            int toolsRemoved,
            int resourcesAdded,
            int resourcesUpdated,
            int resourcesRemoved,
            int promptsAdded,
            int promptsUpdated,
            int promptsRemoved) {
        static RefreshResult skipped(GatewayRecord gateway) {
            return new RefreshResult(gateway, false, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        }
    }

    private record Delta(int added, int updated, int removed) {
        boolean changed() { return added != 0 || updated != 0 || removed != 0; }
    }

    private static <T> Delta delta(List<T> previous, List<T> current,
                                   java.util.function.Function<T, String> id,
                                   java.util.function.BiPredicate<T, T> same) {
        java.util.Map<String, T> oldById = new java.util.HashMap<>();
        for (T value : previous) oldById.put(id.apply(value), value);
        Set<String> retained = new HashSet<>();
        int added = 0;
        int updated = 0;
        for (T value : current) {
            String valueId = id.apply(value);
            T old = oldById.get(valueId);
            if (old == null) added++;
            else {
                retained.add(valueId);
                if (!same.test(old, value)) updated++;
            }
        }
        return new Delta(added, updated, oldById.size() - retained.size());
    }

    private static boolean sameToolRecord(ToolRecord old, ToolRecord value) {
        return old != null && Objects.equals(old.name(), value.name())
                && Objects.equals(old.description(), value.description())
                && Objects.equals(old.inputSchema(), value.inputSchema())
                && Objects.equals(old.outputSchema(), value.outputSchema())
                && Objects.equals(old.annotations(), value.annotations())
                && Objects.equals(old.meta(), value.meta())
                && old.enabled() == value.enabled()
                && old.visibility() == value.visibility()
                && Objects.equals(old.teamId(), value.teamId())
                && Objects.equals(old.ownerId(), value.ownerId());
    }

    private static boolean sameResourceRecord(ResourceRecord old, ResourceRecord value) {
        return old != null && Objects.equals(old.uri(), value.uri())
                && Objects.equals(old.name(), value.name())
                && Objects.equals(old.description(), value.description())
                && Objects.equals(old.mimeType(), value.mimeType())
                && Objects.equals(old.meta(), value.meta())
                && old.enabled() == value.enabled()
                && old.visibility() == value.visibility()
                && Objects.equals(old.teamId(), value.teamId())
                && Objects.equals(old.ownerId(), value.ownerId());
    }

    private static boolean samePromptRecord(PromptRecord old, PromptRecord value) {
        return old != null && Objects.equals(old.name(), value.name())
                && Objects.equals(old.description(), value.description())
                && Objects.equals(old.arguments(), value.arguments())
                && Objects.equals(old.meta(), value.meta())
                && old.enabled() == value.enabled()
                && old.visibility() == value.visibility()
                && Objects.equals(old.teamId(), value.teamId())
                && Objects.equals(old.ownerId(), value.ownerId());
    }

    private static void publishBestEffort(String kind, CheckedAction action) {
'''
if text.count(insert_anchor) != 1:
    raise SystemExit('GatewayRegistryService helper anchor missing')
text = text.replace(insert_anchor, helpers, 1)
# Make legacy list comparators reuse the exact per-record equality definition so delta/list_changed cannot drift.
start = text.index('    private static boolean sameTools(')
end = text.index('\n}\n', start)
old_tail = text[start:end]
new_tail = '''    private static boolean sameTools(List<ToolRecord> left, List<ToolRecord> right) {
        return !delta(left, right, ToolRecord::id, GatewayRegistryService::sameToolRecord).changed();
    }

    private static boolean sameResources(List<ResourceRecord> left, List<ResourceRecord> right) {
        return !delta(left, right, ResourceRecord::id, GatewayRegistryService::sameResourceRecord).changed();
    }

    private static boolean samePrompts(List<PromptRecord> left, List<PromptRecord> right) {
        return !delta(left, right, PromptRecord::id, GatewayRegistryService::samePromptRecord).changed();
    }
'''
text = text[:start] + new_tail + text[end:]
write(p, text)

# Management API: add Context Forge-compatible tools/refresh route, exact deltas, and safe auth-required errors.
p = 'core/src/main/java/icu/funkye/clever/management/ManagementApi.java'
text = read(p)
anchor = 'import icu.funkye.clever.localcatalog.LocalToolRecord;\n'
if text.count(anchor) != 1:
    raise SystemExit('ManagementApi import anchor missing')
text = text.replace(anchor, anchor + 'import icu.funkye.clever.mcp.McpServiceException;\n', 1)
anchor = '''        router.post("/gateways/{id}/refresh", secure("gateways.update", AuditAction.EXECUTE, "gateway", this::refreshGateway));
'''
if text.count(anchor) != 1:
    raise SystemExit('ManagementApi route anchor missing')
text = text.replace(anchor, anchor + '''        router.post("/gateways/{id}/tools/refresh", secure("gateways.update", AuditAction.EXECUTE, "gateway", this::refreshGatewayCatalog));
''', 1)
start = text.index('    private GatewayResponse refreshGateway(GatewayRequest request) throws Exception {')
end = text.index('    private GatewayResponse listTools(GatewayRequest request) throws Exception {', start)
new_methods = '''    private GatewayResponse refreshGateway(GatewayRequest request) throws Exception {
        GatewayRecord existing = store.getGateway(request.pathParam("id")).orElse(null);
        if (existing == null || !visible(request.principal(), existing)) return error(404, "Gateway not found");
        if (!can(request.principal(), "gateways.update", existing)) return error(403, "Missing permission for Gateway scope");
        try {
            GatewayRecord refreshed = registry.refresh(existing.id(), request);
            return GatewayResponse.json(200, gatewayJson(refreshed).toString());
        } catch (McpServiceException e) {
            return refreshMcpFailure(existing, e);
        }
    }

    /** Context Forge-compatible manual catalog refresh with deterministic delta counts. */
    private GatewayResponse refreshGatewayCatalog(GatewayRequest request) throws Exception {
        GatewayRecord existing = store.getGateway(request.pathParam("id")).orElse(null);
        if (existing == null || !visible(request.principal(), existing)) return error(404, "Gateway not found");
        if (!can(request.principal(), "gateways.update", existing)) return error(403, "Missing permission for Gateway scope");
        if (!existing.enabled()) return error(409, "Gateway is disabled");
        try {
            GatewayRegistryService.RefreshResult result = registry.refreshCatalog(existing.id(), request);
            return GatewayResponse.json(200, refreshResultJson(result).toString());
        } catch (McpServiceException e) {
            return refreshMcpFailure(existing, e);
        }
    }

    private static ObjectNode refreshResultJson(GatewayRegistryService.RefreshResult result) {
        ObjectNode body = JSON.createObjectNode();
        body.put("success", true);
        body.put("gateway_id", result.gateway().id());
        body.put("refreshed", result.refreshed());
        body.put("tools_added", result.toolsAdded());
        body.put("tools_updated", result.toolsUpdated());
        body.put("tools_removed", result.toolsRemoved());
        body.put("resources_added", result.resourcesAdded());
        body.put("resources_updated", result.resourcesUpdated());
        body.put("resources_removed", result.resourcesRemoved());
        body.put("prompts_added", result.promptsAdded());
        body.put("prompts_updated", result.promptsUpdated());
        body.put("prompts_removed", result.promptsRemoved());
        body.put("tool_count", result.gateway().toolCount());
        body.put("resource_count", result.gateway().resourceCount());
        body.put("prompt_count", result.gateway().promptCount());
        return body;
    }

    private static GatewayResponse refreshMcpFailure(GatewayRecord gateway, McpServiceException error) {
        if (error.code() == -32004) {
            ObjectNode body = JSON.createObjectNode();
            body.put("detail", "Gateway refresh requires a valid caller-scoped upstream credential");
            body.put("gateway_id", gateway.id());
            if ("authorization_code".equalsIgnoreCase(oauthGrantType(gateway))) {
                body.put("authorize_url", "/oauth/authorize/" + gateway.id());
            }
            return GatewayResponse.json(409, body.toString());
        }
        return error(502, "Gateway refresh failed because the upstream request could not be completed");
    }

    private static String oauthGrantType(GatewayRecord gateway) {
        JsonNode config = gateway == null ? null : gateway.oauthConfig();
        return config == null || !config.isObject() ? "" : config.path("grant_type").asText("");
    }

'''
text = text[:start] + new_methods + text[end:]
write(p, text)

# OAuth fetch-tools: token-exchange has no consent/status step; use the same authenticated manual-refresh pipeline.
p = 'core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java'
text = read(p)
start = text.index('    private GatewayResponse fetchTools(GatewayRequest request) {')
end = text.index('    private GatewayResponse revoke(GatewayRequest request) {', start)
new_fetch = '''    private GatewayResponse fetchTools(GatewayRequest request) {
        Principal principal = authenticatedUser(request, "refresh the Gateway catalog");
        if (principal == null) return unauthorizedOrForbidden(request, "refresh the Gateway catalog");
        GatewayRequest authenticated = request.withPrincipal(principal);
        GatewayResponse response;
        GatewayRecord gateway = null;
        try {
            gateway = registry.getGateway(request.pathParam("id")).orElse(null);
            if (gateway == null || !visible(principal, gateway)) {
                response = error(404, "Gateway not found");
            } else if (!PermissionPolicy.can(principal, "gateways.update", gateway.visibility(), gateway.teamId(), gateway.ownerId())) {
                response = error(403, "Missing gateways.update permission for Gateway scope");
            } else {
                String grantType = gatewayGrantType(gateway);
                if (!("authorization_code".equals(grantType) || "token-exchange".equals(grantType))) {
                    response = error(400, "Gateway is not configured for an interactive or token-exchange OAuth catalog refresh");
                } else if (requiresStoredAuthorization(gateway)) {
                    GatewayOAuthTokenProvider.AuthorizationStatus status = oauth.authorizationStatus(gateway, principal.subject());
                    if (!status.authorized()) {
                        ObjectNode body = JSON.createObjectNode();
                        body.put("detail", "Gateway OAuth authorization is required before fetching the catalog");
                        body.put("gateway_id", gateway.id());
                        body.put("authorize_url", "/oauth/authorize/" + gateway.id());
                        response = noStoreJson(409, body);
                    } else {
                        response = noStoreJson(200, catalogRefreshJson(gatewayRegistry.refreshCatalog(gateway.id(), authenticated)));
                    }
                } else {
                    // RFC 8693 token exchange has no consent step. The inbound caller JWT is exchanged on demand;
                    // only the exchanged bearer reaches the MCP server.
                    response = noStoreJson(200, catalogRefreshJson(gatewayRegistry.refreshCatalog(gateway.id(), authenticated)));
                }
            }
        } catch (McpServiceException e) {
            if (e.code() == -32004) {
                ObjectNode body = JSON.createObjectNode();
                body.put("detail", "A valid caller credential is required to refresh this Gateway catalog");
                if (gateway != null) body.put("gateway_id", gateway.id());
                response = noStoreJson(400, body);
            } else {
                response = error(502, "Unable to refresh the Gateway catalog through upstream OAuth");
            }
        } catch (IllegalArgumentException e) {
            response = error(400, e.getMessage());
        } catch (Exception e) {
            response = error(502, "Unable to fetch the Gateway catalog");
        }
        ManagementAuditSupport.record(audit, authenticated, AuditAction.EXECUTE, "gateway",
                "gateways.update", response);
        return response;
    }

    static String gatewayGrantType(GatewayRecord gateway) {
        JsonNode config = gateway == null ? null : gateway.oauthConfig();
        return config == null || !config.isObject()
                ? "" : config.path("grant_type").asText("").trim().toLowerCase(Locale.ROOT);
    }

    static boolean requiresStoredAuthorization(GatewayRecord gateway) {
        return "authorization_code".equals(gatewayGrantType(gateway));
    }

    private ObjectNode catalogRefreshJson(GatewayRegistryService.RefreshResult result) {
        ObjectNode body = JSON.createObjectNode();
        body.put("success", true);
        body.put("gateway_id", result.gateway().id());
        body.put("tools_added", result.toolsAdded());
        body.put("tools_updated", result.toolsUpdated());
        body.put("tools_removed", result.toolsRemoved());
        body.put("resources_added", result.resourcesAdded());
        body.put("resources_updated", result.resourcesUpdated());
        body.put("resources_removed", result.resourcesRemoved());
        body.put("prompts_added", result.promptsAdded());
        body.put("prompts_updated", result.promptsUpdated());
        body.put("prompts_removed", result.promptsRemoved());
        body.put("tool_count", result.gateway().toolCount());
        body.put("resource_count", result.gateway().resourceCount());
        body.put("prompt_count", result.gateway().promptCount());
        return body;
    }

'''
text = text[:start] + new_fetch + text[end:]
write(p, text)

# API classification regression: token exchange must not call authorizationStatus/consent path.
p = 'core/src/test/java/icu/funkye/clever/oauth/GatewayOAuthApiTest.java'
text = read(p)
text = text.replace('import icu.funkye.clever.auth.Principal;\n', '''import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import com.fasterxml.jackson.databind.ObjectMapper;
''', 1)
anchor = '\n}\n'
idx = text.rfind(anchor)
if idx < 0:
    raise SystemExit('GatewayOAuthApiTest final brace missing')
addition = '''
    @Test
    void tokenExchangeFetchToolsUsesOnDemandRefreshInsteadOfInteractiveAuthorizationStatus() {
        var json = new ObjectMapper().createObjectNode();
        json.put("grant_type", "token-exchange");
        GatewayRecord tokenExchange = gateway("tx", json);
        assertThat(GatewayOAuthApi.gatewayGrantType(tokenExchange)).isEqualTo("token-exchange");
        assertThat(GatewayOAuthApi.requiresStoredAuthorization(tokenExchange)).isFalse();

        var authCodeJson = new ObjectMapper().createObjectNode();
        authCodeJson.put("grant_type", "authorization_code");
        GatewayRecord authCode = gateway("code", authCodeJson);
        assertThat(GatewayOAuthApi.requiresStoredAuthorization(authCode)).isTrue();
    }

    private static GatewayRecord gateway(String id, com.fasterxml.jackson.databind.JsonNode oauthConfig) {
        return new GatewayRecord(id, id, "https://mcp.example/mcp", "STREAMABLEHTTP", "oauth", oauthConfig,
                true, Visibility.PRIVATE, null, "alice", Map.of(), List.of(), 1, 1, 0, 0, 0, 0);
    }
'''
text = text[:idx] + addition + text[idx:]
write(p, text)

# Real loopback refresh E2E: exact deltas, failure atomicity, and caller-scoped background no-op.
write('core/src/test/java/icu/funkye/clever/upstream/GatewayRegistryRefreshE2ETest.java', r'''package icu.funkye.clever.upstream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.GatewayRegistryService;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class GatewayRegistryRefreshE2ETest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void refreshReportsExactDeltasAndFailureNeverDestroysCommittedSnapshot() throws Exception {
        AtomicBoolean malformedTools = new AtomicBoolean();
        try (CatalogServer server = new CatalogServer(malformedTools)) {
            MemoryStore store = new MemoryStore(openGateway("g1", server.url()));
            GatewayRegistryService registry = new GatewayRegistryService(store, client());

            GatewayRegistryService.RefreshResult result = registry.refreshCatalog("g1", null);
            assertThat(result.refreshed()).isTrue();
            assertThat(result.toolsAdded()).isEqualTo(1);
            assertThat(result.resourcesAdded()).isEqualTo(1);
            assertThat(result.promptsAdded()).isEqualTo(1);
            assertThat(result.toolsUpdated() + result.toolsRemoved()
                    + result.resourcesUpdated() + result.resourcesRemoved()
                    + result.promptsUpdated() + result.promptsRemoved()).isZero();
            assertThat(store.listTools(true)).extracting(ToolRecord::name).containsExactly("weather");
            assertThat(store.listResources(true)).extracting(ResourceRecord::uri).containsExactly("demo://one");
            assertThat(store.listPrompts(true)).extracting(PromptRecord::name).containsExactly("hello");

            malformedTools.set(true);
            assertThatThrownBy(() -> registry.refreshCatalog("g1", null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("inputSchema");

            // Parsing is completed before replaceSnapshot, so a bad discovery response cannot erase the last
            // authoritative catalog that callers are already using.
            assertThat(store.listTools(true)).extracting(ToolRecord::name).containsExactly("weather");
            assertThat(store.listResources(true)).extracting(ResourceRecord::uri).containsExactly("demo://one");
            assertThat(store.listPrompts(true)).extracting(PromptRecord::name).containsExactly("hello");
        }
    }

    @Test
    void callerScopedGatewayNeverRefreshesInBackgroundWithoutCallerIdentity() throws Exception {
        AtomicBoolean malformed = new AtomicBoolean();
        try (CatalogServer server = new CatalogServer(malformed)) {
            ObjectNode oauth = JSON.createObjectNode().put("grant_type", "authorization_code");
            GatewayRecord gateway = new GatewayRecord("g2", "g2", server.url(), "STREAMABLEHTTP", "oauth", oauth,
                    true, Visibility.PRIVATE, null, "alice", Map.of(), List.of(), 1, 1, 0, 0, 0, 0);
            MemoryStore store = new MemoryStore(gateway);
            GatewayRegistryService registry = new GatewayRegistryService(store, client());

            GatewayRegistryService.RefreshResult result = registry.refreshCatalog("g2", null);
            assertThat(result.refreshed()).isFalse();
            assertThat(server.requests()).isZero();
            assertThat(store.listTools(true)).isEmpty();
        }
    }

    private static GatewayRecord openGateway(String id, String url) {
        return new GatewayRecord(id, id, url, "STREAMABLEHTTP", "open", null,
                true, Visibility.PUBLIC, null, null, Map.of(), List.of(), 1, 1, 0, 0, 0, 0);
    }

    private static McpUpstreamClient client() {
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(
                http, Duration.ofSeconds(2), 1_048_576, 0, policy);
        return new McpUpstreamClient(http, Duration.ofSeconds(2), 1_048_576, policy, oauth);
    }

    private static final class CatalogServer implements AutoCloseable {
        private final HttpServer server;
        private final AtomicBoolean malformedTools;
        private final AtomicInteger requests = new AtomicInteger();

        CatalogServer(AtomicBoolean malformedTools) throws Exception {
            this.malformedTools = malformedTools;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/mcp", this::handle);
            server.start();
        }

        String url() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp"; }
        int requests() { return requests.get(); }

        private void handle(HttpExchange exchange) {
            try {
                requests.incrementAndGet();
                JsonNode request = JSON.readTree(exchange.getRequestBody());
                String method = request.path("method").asText();
                ObjectNode result = JSON.createObjectNode();
                result.put("resultType", "complete");
                switch (method) {
                    case "server/discover" -> {
                        result.putArray("supportedVersions").add("2026-07-28");
                        ObjectNode caps = result.putObject("capabilities");
                        caps.putObject("tools");
                        caps.putObject("resources");
                        caps.putObject("prompts");
                    }
                    case "tools/list" -> {
                        var tools = result.putArray("tools");
                        ObjectNode tool = tools.addObject().put("name", "weather").put("description", "Weather");
                        if (!malformedTools.get()) tool.putObject("inputSchema").put("type", "object");
                    }
                    case "resources/list" -> result.putArray("resources").addObject()
                            .put("uri", "demo://one").put("name", "one");
                    case "prompts/list" -> result.putArray("prompts").addObject()
                            .put("name", "hello").putArray("arguments");
                    default -> throw new IllegalArgumentException("unexpected method " + method);
                }
                ObjectNode envelope = JSON.createObjectNode();
                envelope.put("jsonrpc", "2.0");
                envelope.set("id", request.get("id"));
                envelope.set("result", result);
                byte[] payload = JSON.writeValueAsBytes(envelope);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
            } catch (Exception e) {
                try { exchange.sendResponseHeaders(500, -1); } catch (Exception ignored) { }
            } finally {
                exchange.close();
            }
        }

        @Override public void close() { server.stop(0); }
    }

    private static final class MemoryStore implements RegistryStore {
        private GatewayRecord gateway;
        private List<ToolRecord> tools = new ArrayList<>();
        private List<ResourceRecord> resources = new ArrayList<>();
        private List<PromptRecord> prompts = new ArrayList<>();

        MemoryStore(GatewayRecord gateway) { this.gateway = gateway; }
        @Override public List<GatewayRecord> listGateways() { return List.of(gateway); }
        @Override public Optional<GatewayRecord> getGateway(String id) { return gateway.id().equals(id) ? Optional.of(gateway) : Optional.empty(); }
        @Override public GatewayRecord createGateway(GatewayRecord value) { gateway = value; return value; }
        @Override public GatewayRecord updateGateway(GatewayRecord value) { gateway = value; return value; }
        @Override public boolean deleteGateway(String id) { return false; }
        @Override public void replaceSnapshot(String gatewayId, List<ToolRecord> newTools,
                                              List<ResourceRecord> newResources, List<PromptRecord> newPrompts) {
            tools = List.copyOf(newTools);
            resources = List.copyOf(newResources);
            prompts = List.copyOf(newPrompts);
            gateway = new GatewayRecord(gateway.id(), gateway.name(), gateway.url(), gateway.transport(), gateway.authType(),
                    gateway.oauthConfig(), gateway.enabled(), gateway.visibility(), gateway.teamId(), gateway.ownerId(),
                    gateway.addHeaders(), gateway.removeHeaders(), gateway.createdAt(), System.currentTimeMillis(),
                    gateway.version() + 1, tools.size(), prompts.size(), resources.size());
        }
        @Override public List<ToolRecord> listTools() { return tools; }
        @Override public List<ToolRecord> listTools(boolean includeInactive) { return tools; }
        @Override public Optional<ToolRecord> getTool(String id) { return tools.stream().filter(v -> v.id().equals(id)).findFirst(); }
        @Override public List<ResourceRecord> listResources() { return resources; }
        @Override public Optional<ResourceRecord> getResource(String id) { return resources.stream().filter(v -> v.id().equals(id)).findFirst(); }
        @Override public List<ResourceRecord> listResources(boolean includeInactive) { return resources; }
        @Override public List<PromptRecord> listPrompts() { return prompts; }
        @Override public Optional<PromptRecord> getPrompt(String id) { return prompts.stream().filter(v -> v.id().equals(id)).findFirst(); }
        @Override public List<PromptRecord> listPrompts(boolean includeInactive) { return prompts; }
        @Override public List<ToolRecord> findToolsByName(String name) { return tools.stream().filter(v -> v.name().equals(name)).toList(); }
        @Override public List<ResourceRecord> findResourcesByUri(String uri) { return resources.stream().filter(v -> v.uri().equals(uri)).toList(); }
        @Override public List<PromptRecord> findPromptsByName(String name) { return prompts.stream().filter(v -> v.name().equals(name)).toList(); }
    }
}
''')

print('materialized gateway refresh parity slice')
