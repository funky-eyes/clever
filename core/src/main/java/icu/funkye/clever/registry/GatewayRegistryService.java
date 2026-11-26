package icu.funkye.clever.registry;

import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.subscriptions.RegistryChangePublisher;
import icu.funkye.clever.upstream.McpUpstreamClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Registers and refreshes MCP backends while keeping authorization policy local to Clever. */
public final class GatewayRegistryService {
    private static final Logger LOG = LoggerFactory.getLogger(GatewayRegistryService.class);
    private static final int MAX_CATALOG_PAGES = 1_024;
    private static final int MAX_CATALOG_ITEMS = 100_000;
    private static final int CATALOG_AGGREGATE_RESPONSE_MULTIPLIER = 4;
    private final RegistryStore store;
    private final McpUpstreamClient upstream;
    private final RegistryChangePublisher changes;
    private final GatewayDiagnosticService diagnostics;

    public GatewayRegistryService(RegistryStore store, McpUpstreamClient upstream) {
        this(store, upstream, null);
    }

    public GatewayRegistryService(RegistryStore store, McpUpstreamClient upstream, RegistryChangePublisher changes) {
        this.store = store;
        this.upstream = upstream;
        this.changes = changes;
        this.diagnostics = new GatewayDiagnosticService(upstream);
    }

    public GatewayRecord createAndRefresh(GatewayRecord gateway) throws Exception {
        validateConfiguration(gateway);
        GatewayRecord created = store.createGateway(gateway);
        // Authorization Code and RFC 8693 token exchange credentials are caller-scoped. Creating a Gateway must
        // not require an anonymous upstream call (which can never have the required user credential). Explicit
        // authenticated refresh populates the catalog after consent/exchange context exists.
        if (created.mode() == GatewayMode.DIRECT_PROXY || requiresCallerScopedAuthentication(created)) {
            // A direct-proxy Gateway has no registered Tool snapshot. Never
            // contact the upstream during registration.
            return created;
        }
        try {
            // The background governance snapshot cannot contain this ID until after the insert.
            // Wait only on this management cold path; invocation still checks the live snapshot.
            if (created.enabled() && upstream != null) upstream.awaitNewGatewayGovernance(created.id());
            refresh(created.id(), null);
            return store.getGateway(created.id()).orElseThrow();
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/registry/GatewayRegistryService.java:58", e);
            // Roll back only the exact row created by this call. A concurrent administrator may have updated the
            // Gateway while discovery was in flight; never let a failed stale refresh delete that newer mutation.
            store.deleteGatewayIfVersion(created.id(), created.version());
            throw e;
        }
    }

    public GatewayRecord refresh(String gatewayId) throws Exception {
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
    public RefreshResult refreshCatalog(String gatewayId, icu.funkye.clever.routing.GatewayRequest inbound)
            throws Exception {
        GatewayRecord gateway = store.getGateway(gatewayId)
                .orElseThrow(() -> new IllegalArgumentException("Gateway not found: " + gatewayId));
        if (!gateway.enabled() || gateway.mode() == GatewayMode.DIRECT_PROXY) {
            return RefreshResult.skipped(gateway);
        }
        if (requiresCallerScopedAuthentication(gateway) && inbound == null) return RefreshResult.skipped(gateway);

        JsonNode discovery = upstream.invoke(gateway, "server/discover", inbound);
        verifyDiscovery(discovery);
        requireShareableCatalogResult(gateway, "server/discover", discovery);
        JsonNode capabilities = discovery.path("capabilities");
        if (!capabilities.isObject()) throw new IllegalArgumentException("server/discover has no capabilities object");
        ArrayNode toolsItems = capability(capabilities, "tools")
                ? fetchAllListItems(gateway, "tools/list", "tools", inbound)
                : tools.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
        ArrayNode resourceItems = capability(capabilities, "resources")
                ? fetchAllListItems(gateway, "resources/list", "resources", inbound)
                : tools.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
        ArrayNode promptItems = capability(capabilities, "prompts")
                ? fetchAllListItems(gateway, "prompts/list", "prompts", inbound)
                : tools.jackson.databind.node.JsonNodeFactory.instance.arrayNode();

        List<ToolRecord> oldTools = store.listTools(true).stream()
                .filter(value -> gateway.id().equals(value.gatewayId()))
                .toList();
        List<ResourceRecord> oldResources = store.listResources(true).stream()
                .filter(value -> gateway.id().equals(value.gatewayId()))
                .toList();
        List<PromptRecord> oldPrompts = store.listPrompts(true).stream()
                .filter(value -> gateway.id().equals(value.gatewayId()))
                .toList();

        long now = System.currentTimeMillis();
        List<ToolRecord> tools = parseTools(gateway, toolsItems, now);
        List<ResourceRecord> resources = parseResources(gateway, resourceItems, now);
        List<PromptRecord> prompts = parsePrompts(gateway, promptItems, now);
        // Delta semantics follow the protocol-visible catalog, not persistence tombstones. A referenced child
        // that disappeared upstream remains stored as enabled=false so its Virtual Server association stays stable;
        // subsequent identical refreshes must not report/remove it again or emit repeated list_changed events.
        Delta toolDelta = delta(
                oldTools.stream().filter(ToolRecord::enabled).toList(),
                tools,
                ToolRecord::id,
                GatewayRegistryService::sameToolRecord);
        Delta resourceDelta = delta(
                oldResources.stream().filter(ResourceRecord::enabled).toList(),
                resources,
                ResourceRecord::id,
                GatewayRegistryService::sameResourceRecord);
        Delta promptDelta = delta(
                oldPrompts.stream().filter(PromptRecord::enabled).toList(),
                prompts,
                PromptRecord::id,
                GatewayRegistryService::samePromptRecord);
        boolean toolsChanged = toolDelta.changed();
        boolean resourcesChanged = resourceDelta.changed();
        boolean promptsChanged = promptDelta.changed();

        boolean notificationsQueued = false;
        if (changes == null) {
            store.replaceSnapshotIfGatewayVersion(gateway.id(), gateway.version(), tools, resources, prompts);
        } else {
            notificationsQueued = store.replaceSnapshotIfGatewayVersionAndEnqueueNotifications(
                    gateway,
                    gateway.version(),
                    tools,
                    resources,
                    prompts,
                    toolsChanged,
                    resourcesChanged,
                    promptsChanged);
        }
        GatewayRecord refreshed = store.getGateway(gateway.id()).orElseThrow();

        if (changes != null && !notificationsQueued) {
            // Non-transactional stores retain the compatibility path. JDBC captures associations and outbox rows
            // under the same Gateway/child locks as the snapshot mutation, eliminating the post-commit crash gap.
            Set<String> toolServers = !toolsChanged
                    ? Set.of()
                    : captureServerIdsBestEffort(
                            "tools",
                            () -> changes.serverIdsForTools(unionIds(
                                    oldTools.stream().map(ToolRecord::id).toList(),
                                    tools.stream().map(ToolRecord::id).toList())));
            Set<String> resourceServers = !resourcesChanged
                    ? Set.of()
                    : captureServerIdsBestEffort(
                            "resources",
                            () -> changes.serverIdsForResources(unionIds(
                                    oldResources.stream()
                                            .map(ResourceRecord::id)
                                            .toList(),
                                    resources.stream().map(ResourceRecord::id).toList())));
            Set<String> promptServers = !promptsChanged
                    ? Set.of()
                    : captureServerIdsBestEffort(
                            "prompts",
                            () -> changes.serverIdsForPrompts(unionIds(
                                    oldPrompts.stream().map(PromptRecord::id).toList(),
                                    prompts.stream().map(PromptRecord::id).toList())));
            if (toolsChanged) publishBestEffort("tools", () -> changes.toolsChanged(refreshed, toolServers));
            if (resourcesChanged)
                publishBestEffort("resources", () -> changes.resourcesChanged(refreshed, resourceServers));
            if (promptsChanged) publishBestEffort("prompts", () -> changes.promptsChanged(refreshed, promptServers));
        }
        return new RefreshResult(
                refreshed,
                true,
                toolDelta.added(),
                toolDelta.updated(),
                toolDelta.removed(),
                resourceDelta.added(),
                resourceDelta.updated(),
                resourceDelta.removed(),
                promptDelta.added(),
                promptDelta.updated(),
                promptDelta.removed());
    }

    private ArrayNode fetchAllListItems(
            GatewayRecord gateway, String method, String field, icu.funkye.clever.routing.GatewayRequest inbound)
            throws Exception {
        ArrayNode merged = tools.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
        Set<String> seenCursors = new HashSet<>();
        String cursor = null;
        CatalogBudget budget = new CatalogBudget(0, 0, 0);
        long maxAggregateBytes = Math.max(
                upstream.maxResponseBytes(),
                (long) upstream.maxResponseBytes() * CATALOG_AGGREGATE_RESPONSE_MULTIPLIER);
        while (true) {
            ObjectNode params = tools.jackson.databind.node.JsonNodeFactory.instance.objectNode();
            if (cursor != null) params.put("cursor", cursor);
            JsonNode result = upstream.invoke(gateway, method, null, params, inbound, gateway.teamId());
            requireShareableCatalogResult(gateway, method, result);
            JsonNode items = result.get(field);
            if (items == null || !items.isArray()) {
                throw new IllegalArgumentException(method + " returned no " + field + " array");
            }
            budget = addCatalogPage(
                    method, budget, result, items.size(), MAX_CATALOG_PAGES, MAX_CATALOG_ITEMS, maxAggregateBytes);
            for (JsonNode item : items) merged.add(item.deepCopy());

            JsonNode next = result.get("nextCursor");
            if (next == null) return merged;
            String nextCursor = next.asText();
            if (!seenCursors.add(nextCursor)) {
                throw new IllegalArgumentException(method + " returned a repeated nextCursor");
            }
            cursor = nextCursor;
        }
    }

    static CatalogBudget addCatalogPage(
            String method,
            CatalogBudget current,
            JsonNode result,
            int pageItems,
            int maxPages,
            int maxItems,
            long maxBytes) {
        if (current.pages() >= maxPages) {
            throw new IllegalArgumentException(method + " exceeded the catalog pagination page limit");
        }
        if (pageItems < 0 || current.items() > maxItems - pageItems) {
            throw new IllegalArgumentException(method + " exceeded the catalog item limit");
        }
        long pageBytes = result.toString().getBytes(StandardCharsets.UTF_8).length;
        if (pageBytes > maxBytes || current.bytes() > maxBytes - pageBytes) {
            throw new IllegalArgumentException(method + " exceeded the catalog aggregate byte limit");
        }
        return new CatalogBudget(current.pages() + 1, current.items() + pageItems, current.bytes() + pageBytes);
    }

    record CatalogBudget(int pages, int items, long bytes) {}

    static void requireShareableCatalogResult(GatewayRecord gateway, String method, JsonNode result)
            throws McpServiceException {
        if (!requiresCallerScopedAuthentication(gateway)) return;
        if (result == null || !"public".equals(result.path("cacheScope").asText())) {
            throw new McpServiceException(
                    -32001,
                    "Caller-scoped Gateway " + method
                            + " must return cacheScope=public before Clever can persist a shared catalog snapshot");
        }
    }

    /** Validates static egress/configuration boundaries without requiring an end-user credential. */
    public void validateConfiguration(GatewayRecord gateway) throws Exception {
        if (upstream != null) upstream.validateConfiguration(gateway);
    }

    /** Runs a read-only raw HTTP connectivity probe. */
    public GatewayDiagnosticService.ConnectivityResult testConnectivity(
            GatewayRecord gateway,
            icu.funkye.clever.routing.GatewayRequest inbound,
            String method,
            JsonNode body,
            Map<String, String> diagnosticHeaders) {
        return diagnostics.testConnectivity(gateway, inbound, method, body, diagnosticHeaders);
    }

    public GatewayDiagnosticService.ConnectivityResult testConnectivity(
            GatewayRecord gateway,
            icu.funkye.clever.routing.GatewayRequest inbound,
            String method,
            JsonNode body,
            String contentType,
            Map<String, String> diagnosticHeaders) {
        return diagnostics.testConnectivity(gateway, inbound, method, body, contentType, diagnosticHeaders);
    }

    public GatewayDiagnosticService.ConnectivityResult testConnectivity(
            GatewayRecord gateway,
            icu.funkye.clever.routing.GatewayRequest inbound,
            String method,
            JsonNode body,
            String contentType,
            Map<String, String> diagnosticHeaders,
            String targetUrl) {
        return diagnostics.testConnectivity(gateway, inbound, method, body, contentType, diagnosticHeaders, targetUrl);
    }

    /** Runs a read-only MCP handshake probe without mutating the registry or gateway health state. */
    public GatewayDiagnosticService.HandshakeResult testHandshake(
            GatewayRecord gateway,
            icu.funkye.clever.routing.GatewayRequest inbound,
            Map<String, String> diagnosticHeaders) {
        return diagnostics.testHandshake(gateway, inbound, diagnosticHeaders);
    }

    public GatewayDiagnosticService.HandshakeResult testHandshake(
            GatewayRecord gateway,
            icu.funkye.clever.routing.GatewayRequest inbound,
            Map<String, String> diagnosticHeaders,
            String targetUrl) {
        return diagnostics.testHandshake(gateway, inbound, diagnosticHeaders, targetUrl);
    }

    /** Validates a caller's existing OAuth authorization without changing stored tokens or Gateway state. */
    public GatewayDiagnosticService.PostAuthorizationResult testPostAuthorization(
            GatewayRecord gateway, icu.funkye.clever.routing.GatewayRequest inbound) {
        return diagnostics.testPostAuthorization(gateway, inbound);
    }

    public GatewayDiagnosticService.PostAuthorizationResult testPostAuthorization(
            GatewayRecord gateway, icu.funkye.clever.routing.GatewayRequest inbound, String targetUrl) {
        return diagnostics.testPostAuthorization(gateway, inbound, targetUrl);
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

    /** Exact catalog delta returned by manual refresh APIs. */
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
        boolean changed() {
            return added != 0 || updated != 0 || removed != 0;
        }
    }

    private static <T> Delta delta(
            List<T> previous,
            List<T> current,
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
        return old != null
                && Objects.equals(old.name(), value.name())
                && Objects.equals(old.description(), value.description())
                && Objects.equals(old.inputSchema(), value.inputSchema())
                && Objects.equals(old.outputSchema(), value.outputSchema())
                && Objects.equals(old.annotations(), value.annotations())
                && Objects.equals(old.meta(), value.meta())
                && Objects.equals(old.descriptor(), value.descriptor())
                && old.enabled() == value.enabled()
                && old.visibility() == value.visibility()
                && Objects.equals(old.teamId(), value.teamId())
                && Objects.equals(old.ownerId(), value.ownerId());
    }

    private static boolean sameResourceRecord(ResourceRecord old, ResourceRecord value) {
        return old != null
                && Objects.equals(old.uri(), value.uri())
                && Objects.equals(old.name(), value.name())
                && Objects.equals(old.description(), value.description())
                && Objects.equals(old.mimeType(), value.mimeType())
                && Objects.equals(old.meta(), value.meta())
                && Objects.equals(old.descriptor(), value.descriptor())
                && old.enabled() == value.enabled()
                && old.visibility() == value.visibility()
                && Objects.equals(old.teamId(), value.teamId())
                && Objects.equals(old.ownerId(), value.ownerId());
    }

    private static boolean samePromptRecord(PromptRecord old, PromptRecord value) {
        return old != null
                && Objects.equals(old.name(), value.name())
                && Objects.equals(old.description(), value.description())
                && Objects.equals(old.arguments(), value.arguments())
                && Objects.equals(old.meta(), value.meta())
                && Objects.equals(old.descriptor(), value.descriptor())
                && old.enabled() == value.enabled()
                && old.visibility() == value.visibility()
                && Objects.equals(old.teamId(), value.teamId())
                && Objects.equals(old.ownerId(), value.ownerId());
    }

    private static Set<String> captureServerIdsBestEffort(String kind, CheckedServerIds action) {
        try {
            return Set.copyOf(action.get());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/registry/GatewayRegistryService.java:376", e);
            // The catalog mutation is already committed. Association-impact lookup is notification-only and
            // must not turn a successful refresh into a false failure response.
            LOG.warn("Registry refresh committed but {} Server impact capture failed", kind, e);
            return Set.of();
        }
    }

    private static void publishBestEffort(String kind, CheckedAction action) {
        try {
            action.run();
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/registry/GatewayRegistryService.java:389", e);
            // Registry snapshot is already committed. A notification-journal outage must not turn a
            // successful refresh into a false failure that invites callers to roll back good data.
            LOG.warn("Registry refresh committed but {} list_changed publication failed", kind, e);
        }
    }

    @FunctionalInterface
    private interface CheckedServerIds {
        Set<String> get() throws Exception;
    }

    @FunctionalInterface
    private interface CheckedAction {
        void run() throws Exception;
    }

    private static boolean capability(JsonNode capabilities, String name) {
        JsonNode value = capabilities.get(name);
        return value != null && value.isObject();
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
            result.add(new ToolRecord(
                    stableId(gateway.id(), "tool", name),
                    gateway.id(),
                    name,
                    text(item, "description"),
                    inputSchema.deepCopy(),
                    copy(item.get("outputSchema")),
                    copy(item.get("annotations")),
                    copy(item.get("_meta")),
                    item.deepCopy(),
                    true,
                    childVisibility(gateway),
                    gateway.teamId(),
                    gateway.ownerId(),
                    now,
                    now,
                    0));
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
            result.add(new ResourceRecord(
                    stableId(gateway.id(), "resource", uri),
                    gateway.id(),
                    uri,
                    text(item, "name"),
                    text(item, "description"),
                    text(item, "mimeType"),
                    copy(item.get("_meta")),
                    item.deepCopy(),
                    true,
                    childVisibility(gateway),
                    gateway.teamId(),
                    gateway.ownerId(),
                    now,
                    now,
                    0));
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
            if (arguments == null || !arguments.isArray())
                arguments = new ArrayNode(tools.jackson.databind.node.JsonNodeFactory.instance);
            result.add(new PromptRecord(
                    stableId(gateway.id(), "prompt", name),
                    gateway.id(),
                    name,
                    text(item, "description"),
                    arguments.deepCopy(),
                    copy(item.get("_meta")),
                    item.deepCopy(),
                    true,
                    childVisibility(gateway),
                    gateway.teamId(),
                    gateway.ownerId(),
                    now,
                    now,
                    0));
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
        return UUID.nameUUIDFromBytes((gatewayId + '\n' + type + '\n' + key).getBytes(StandardCharsets.UTF_8))
                .toString();
    }

    private static Set<String> unionIds(List<String> left, List<String> right) {
        LinkedHashSet<String> result = new LinkedHashSet<>(left);
        result.addAll(right);
        return Set.copyOf(result);
    }

    private static boolean sameTools(List<ToolRecord> left, List<ToolRecord> right) {
        return !delta(left, right, ToolRecord::id, GatewayRegistryService::sameToolRecord)
                .changed();
    }

    private static boolean sameResources(List<ResourceRecord> left, List<ResourceRecord> right) {
        return !delta(left, right, ResourceRecord::id, GatewayRegistryService::sameResourceRecord)
                .changed();
    }

    private static boolean samePrompts(List<PromptRecord> left, List<PromptRecord> right) {
        return !delta(left, right, PromptRecord::id, GatewayRegistryService::samePromptRecord)
                .changed();
    }
}
