package icu.funkye.clever.registry;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.upstream.McpUpstreamClient;
import icu.funkye.clever.subscriptions.RegistryChangePublisher;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Registers and refreshes MCP backends while keeping authorization policy local to Clever. */
public final class GatewayRegistryService {
    private static final Logger LOG = LoggerFactory.getLogger(GatewayRegistryService.class);
    private final RegistryStore store;
    private final McpUpstreamClient upstream;
    private final RegistryChangePublisher changes;

    public GatewayRegistryService(RegistryStore store, McpUpstreamClient upstream) {
        this(store, upstream, null);
    }

    public GatewayRegistryService(RegistryStore store, McpUpstreamClient upstream,
                                  RegistryChangePublisher changes) {
        this.store = store;
        this.upstream = upstream;
        this.changes = changes;
    }

    public GatewayRecord createAndRefresh(GatewayRecord gateway) throws Exception {
        validateConfiguration(gateway);
        GatewayRecord created = store.createGateway(gateway);
        // Authorization Code and RFC 8693 token exchange credentials are caller-scoped. Creating a Gateway must
        // not require an anonymous upstream call (which can never have the required user credential). Explicit
        // authenticated refresh populates the catalog after consent/exchange context exists.
        if (requiresCallerScopedAuthentication(created)) return created;
        try {
            refresh(created.id(), null);
            return store.getGateway(created.id()).orElseThrow();
        } catch (Exception e) {
            store.deleteGateway(created.id());
            throw e;
        }
    }

    public GatewayRecord refresh(String gatewayId) throws Exception {
        return refresh(gatewayId, null);
    }

    /** Refreshes a Gateway catalog using the caller identity when upstream OAuth is user-scoped. */
    public GatewayRecord refresh(String gatewayId, icu.funkye.clever.routing.GatewayRequest inbound) throws Exception {
        GatewayRecord gateway = store.getGateway(gatewayId)
                .orElseThrow(() -> new IllegalArgumentException("Gateway not found: " + gatewayId));
        if (!gateway.enabled()) return gateway;
        if (requiresCallerScopedAuthentication(gateway) && inbound == null) return gateway;

        JsonNode discovery = upstream.invoke(gateway, "server/discover", inbound);
        verifyDiscovery(discovery);
        JsonNode capabilities = discovery.path("capabilities");
        if (!capabilities.isObject()) throw new IllegalArgumentException("server/discover has no capabilities object");
        JsonNode toolsResult = capability(capabilities, "tools")
                ? upstream.invoke(gateway, "tools/list", inbound) : emptyListResult("tools");
        JsonNode resourcesResult = capability(capabilities, "resources")
                ? upstream.invoke(gateway, "resources/list", inbound) : emptyListResult("resources");
        JsonNode promptsResult = capability(capabilities, "prompts")
                ? upstream.invoke(gateway, "prompts/list", inbound) : emptyListResult("prompts");

        List<ToolRecord> oldTools = store.listTools(true).stream()
                .filter(value -> gateway.id().equals(value.gatewayId())).toList();
        List<ResourceRecord> oldResources = store.listResources(true).stream()
                .filter(value -> gateway.id().equals(value.gatewayId())).toList();
        List<PromptRecord> oldPrompts = store.listPrompts(true).stream()
                .filter(value -> gateway.id().equals(value.gatewayId())).toList();

        long now = System.currentTimeMillis();
        List<ToolRecord> tools = parseTools(gateway, toolsResult.path("tools"), now);
        List<ResourceRecord> resources = parseResources(gateway, resourcesResult.path("resources"), now);
        List<PromptRecord> prompts = parsePrompts(gateway, promptsResult.path("prompts"), now);
        boolean toolsChanged = !sameTools(oldTools, tools);
        boolean resourcesChanged = !sameResources(oldResources, resources);
        boolean promptsChanged = !samePrompts(oldPrompts, prompts);
        Set<String> toolServers = changes == null ? Set.of()
                : changes.serverIdsForTools(unionIds(oldTools.stream().map(ToolRecord::id).toList(), tools.stream().map(ToolRecord::id).toList()));
        Set<String> resourceServers = changes == null ? Set.of()
                : changes.serverIdsForResources(unionIds(oldResources.stream().map(ResourceRecord::id).toList(), resources.stream().map(ResourceRecord::id).toList()));
        Set<String> promptServers = changes == null ? Set.of()
                : changes.serverIdsForPrompts(unionIds(oldPrompts.stream().map(PromptRecord::id).toList(), prompts.stream().map(PromptRecord::id).toList()));

        store.replaceSnapshot(gateway.id(), tools, resources, prompts);
        GatewayRecord refreshed = store.getGateway(gateway.id()).orElseThrow();
        if (changes != null) {
            if (toolsChanged) publishBestEffort("tools", () -> changes.toolsChanged(refreshed, toolServers));
            if (resourcesChanged) publishBestEffort("resources", () -> changes.resourcesChanged(refreshed, resourceServers));
            if (promptsChanged) publishBestEffort("prompts", () -> changes.promptsChanged(refreshed, promptServers));
        }
        return refreshed;
    }

    /** Validates static egress/configuration boundaries without requiring an end-user credential. */
    public void validateConfiguration(GatewayRecord gateway) throws Exception {
        if (upstream != null) upstream.validateConfiguration(gateway);
    }

    private static boolean requiresCallerScopedAuthentication(GatewayRecord gateway) {
        if (gateway == null) return false;
        if (icu.funkye.clever.upstream.GatewayCredentialResolver.isPerUserCredential(gateway.authType())) return true;
        if (!"oauth".equalsIgnoreCase(gateway.authType())) return false;
        JsonNode config = gateway.oauthConfig();
        if (config == null || !config.isObject()) return false;
        String grant = config.path("grant_type").asText("");
        return "authorization_code".equalsIgnoreCase(grant) || "token-exchange".equalsIgnoreCase(grant);
    }

    private static void publishBestEffort(String kind, CheckedAction action) {
        try {
            action.run();
        } catch (Exception e) {
            // Registry snapshot is already committed. A notification-journal outage must not turn a
            // successful refresh into a false failure that invites callers to roll back good data.
            LOG.warn("Registry refresh committed but {} list_changed publication failed", kind, e);
        }
    }

    @FunctionalInterface
    private interface CheckedAction { void run() throws Exception; }

    private static boolean capability(JsonNode capabilities, String name) {
        JsonNode value = capabilities.get(name);
        return value != null && value.isObject();
    }

    private static ObjectNode emptyListResult(String field) {
        ObjectNode result = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        result.put("resultType", "complete");
        result.putArray(field);
        return result;
    }

    private static void verifyDiscovery(JsonNode result) {
        JsonNode supported = result.path("supportedVersions");
        if (!supported.isArray()) throw new IllegalArgumentException("server/discover has no supportedVersions array");
        for (JsonNode value : supported) {
            if ("2026-07-28".equals(value.asText())) return;
        }
        throw new IllegalArgumentException("Upstream does not support MCP 2026-07-28");
    }

    private static List<ToolRecord> parseTools(GatewayRecord gateway, JsonNode node, long now) {
        ArrayNode values = requireArray(node, "tools");
        List<ToolRecord> result = new ArrayList<>(values.size());
        Set<String> names = new HashSet<>();
        for (JsonNode item : values) {
            if (!item.isObject()) throw new IllegalArgumentException("tools/list contains a non-object tool");
            String name = requiredText(item, "name");
            if (!names.add(name)) throw new IllegalArgumentException("Duplicate upstream tool name: " + name);
            JsonNode inputSchema = item.get("inputSchema");
            if (inputSchema == null || !inputSchema.isObject()) {
                throw new IllegalArgumentException("Tool " + name + " has no object inputSchema");
            }
            result.add(new ToolRecord(stableId(gateway.id(), "tool", name), gateway.id(), name,
                    text(item, "description"), inputSchema.deepCopy(), copy(item.get("outputSchema")),
                    copy(item.get("annotations")), copy(item.get("_meta")), true,
                    childVisibility(gateway), gateway.teamId(), gateway.ownerId(), now, now, 0));
        }
        return List.copyOf(result);
    }

    private static List<ResourceRecord> parseResources(GatewayRecord gateway, JsonNode node, long now) {
        ArrayNode values = requireArray(node, "resources");
        List<ResourceRecord> result = new ArrayList<>(values.size());
        Set<String> uris = new HashSet<>();
        for (JsonNode item : values) {
            if (!item.isObject()) throw new IllegalArgumentException("resources/list contains a non-object resource");
            String uri = requiredText(item, "uri");
            if (!uris.add(uri)) throw new IllegalArgumentException("Duplicate upstream resource URI: " + uri);
            result.add(new ResourceRecord(stableId(gateway.id(), "resource", uri), gateway.id(), uri,
                    text(item, "name"), text(item, "description"), text(item, "mimeType"), copy(item.get("_meta")),
                    true, childVisibility(gateway), gateway.teamId(), gateway.ownerId(), now, now, 0));
        }
        return List.copyOf(result);
    }

    private static List<PromptRecord> parsePrompts(GatewayRecord gateway, JsonNode node, long now) {
        ArrayNode values = requireArray(node, "prompts");
        List<PromptRecord> result = new ArrayList<>(values.size());
        Set<String> names = new HashSet<>();
        for (JsonNode item : values) {
            if (!item.isObject()) throw new IllegalArgumentException("prompts/list contains a non-object prompt");
            String name = requiredText(item, "name");
            if (!names.add(name)) throw new IllegalArgumentException("Duplicate upstream prompt name: " + name);
            JsonNode arguments = item.get("arguments");
            if (arguments == null || !arguments.isArray()) arguments = new ArrayNode(com.fasterxml.jackson.databind.node.JsonNodeFactory.instance);
            result.add(new PromptRecord(stableId(gateway.id(), "prompt", name), gateway.id(), name,
                    text(item, "description"), arguments.deepCopy(), copy(item.get("_meta")), true,
                    childVisibility(gateway), gateway.teamId(), gateway.ownerId(), now, now, 0));
        }
        return List.copyOf(result);
    }

    /** A child can never become broader than the locally configured parent Gateway. */
    private static Visibility childVisibility(GatewayRecord gateway) {
        return switch (gateway.visibility()) {
            case PRIVATE -> Visibility.PRIVATE;
            case TEAM -> Visibility.TEAM;
            case PUBLIC -> Visibility.PUBLIC;
        };
    }

    private static ArrayNode requireArray(JsonNode node, String name) {
        if (!(node instanceof ArrayNode array)) throw new IllegalArgumentException(name + " is not an array");
        return array;
    }

    private static String requiredText(JsonNode node, String field) {
        String value = text(node, field);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + field);
        return value;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private static JsonNode copy(JsonNode value) {
        return value == null || value.isNull() ? null : value.deepCopy();
    }

    private static String stableId(String gatewayId, String type, String key) {
        return UUID.nameUUIDFromBytes((gatewayId + '\n' + type + '\n' + key).getBytes(StandardCharsets.UTF_8)).toString();
    }
    private static Set<String> unionIds(List<String> left, List<String> right) {
        LinkedHashSet<String> result = new LinkedHashSet<>(left);
        result.addAll(right);
        return Set.copyOf(result);
    }

    private static boolean sameTools(List<ToolRecord> left, List<ToolRecord> right) {
        if (left.size() != right.size()) return false;
        java.util.Map<String, ToolRecord> byId = new java.util.HashMap<>();
        left.forEach(value -> byId.put(value.id(), value));
        for (ToolRecord value : right) {
            ToolRecord old = byId.get(value.id());
            if (old == null || !Objects.equals(old.name(), value.name())
                    || !Objects.equals(old.description(), value.description())
                    || !Objects.equals(old.inputSchema(), value.inputSchema())
                    || !Objects.equals(old.outputSchema(), value.outputSchema())
                    || !Objects.equals(old.annotations(), value.annotations())
                    || !Objects.equals(old.meta(), value.meta())
                    || old.enabled() != value.enabled()
                    || old.visibility() != value.visibility()
                    || !Objects.equals(old.teamId(), value.teamId())
                    || !Objects.equals(old.ownerId(), value.ownerId())) return false;
        }
        return true;
    }

    private static boolean sameResources(List<ResourceRecord> left, List<ResourceRecord> right) {
        if (left.size() != right.size()) return false;
        java.util.Map<String, ResourceRecord> byId = new java.util.HashMap<>();
        left.forEach(value -> byId.put(value.id(), value));
        for (ResourceRecord value : right) {
            ResourceRecord old = byId.get(value.id());
            if (old == null || !Objects.equals(old.uri(), value.uri())
                    || !Objects.equals(old.name(), value.name())
                    || !Objects.equals(old.description(), value.description())
                    || !Objects.equals(old.mimeType(), value.mimeType())
                    || !Objects.equals(old.meta(), value.meta())
                    || old.enabled() != value.enabled()
                    || old.visibility() != value.visibility()
                    || !Objects.equals(old.teamId(), value.teamId())
                    || !Objects.equals(old.ownerId(), value.ownerId())) return false;
        }
        return true;
    }

    private static boolean samePrompts(List<PromptRecord> left, List<PromptRecord> right) {
        if (left.size() != right.size()) return false;
        java.util.Map<String, PromptRecord> byId = new java.util.HashMap<>();
        left.forEach(value -> byId.put(value.id(), value));
        for (PromptRecord value : right) {
            PromptRecord old = byId.get(value.id());
            if (old == null || !Objects.equals(old.name(), value.name())
                    || !Objects.equals(old.description(), value.description())
                    || !Objects.equals(old.arguments(), value.arguments())
                    || !Objects.equals(old.meta(), value.meta())
                    || old.enabled() != value.enabled()
                    || old.visibility() != value.visibility()
                    || !Objects.equals(old.teamId(), value.teamId())
                    || !Objects.equals(old.ownerId(), value.ownerId())) return false;
        }
        return true;
    }

}
