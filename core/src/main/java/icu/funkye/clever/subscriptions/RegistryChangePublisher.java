package icu.funkye.clever.subscriptions;

import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.localcatalog.LocalPromptRecord;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.localcatalog.LocalToolRecord;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;

import java.util.LinkedHashSet;
import java.util.Set;

/** Publishes registry-view invalidations with enough scope data for safe multi-replica fan-out. */
public final class RegistryChangePublisher {
    private final NotificationJournal journal;
    private final RegistryStore registry;
    private final ServerStore servers;

    public RegistryChangePublisher(NotificationJournal journal, RegistryStore registry, ServerStore servers) {
        this.journal = journal;
        this.registry = registry;
        this.servers = servers;
    }

    public GatewayImpact captureGatewayImpact(String gatewayId) throws Exception {
        Set<String> tools = new LinkedHashSet<>();
        Set<String> resources = new LinkedHashSet<>();
        Set<String> prompts = new LinkedHashSet<>();
        // Gateway availability/scope mutations only change the protocol-visible catalog for active children.
        // Disabled rows are persistence tombstones that preserve Virtual Server associations and must not generate
        // list_changed noise when the parent Gateway is enabled, disabled, or retargeted.
        for (ToolRecord value : registry.listTools(true)) {
            if (value.enabled() && gatewayId.equals(value.gatewayId())) tools.add(value.id());
        }
        for (ResourceRecord value : registry.listResources(true)) {
            if (value.enabled() && gatewayId.equals(value.gatewayId())) resources.add(value.id());
        }
        for (PromptRecord value : registry.listPrompts(true)) {
            if (value.enabled() && gatewayId.equals(value.gatewayId())) prompts.add(value.id());
        }
        return new GatewayImpact(
                Set.copyOf(tools),
                Set.copyOf(resources),
                Set.copyOf(prompts),
                serverIdsForTools(tools),
                serverIdsForResources(resources),
                serverIdsForPrompts(prompts));
    }

    public Set<String> serverIdsForTools(Set<String> ids) throws Exception {
        return serverIds(ids, Kind.TOOL);
    }

    public Set<String> serverIdsForResources(Set<String> ids) throws Exception {
        return serverIds(ids, Kind.RESOURCE);
    }

    public Set<String> serverIdsForPrompts(Set<String> ids) throws Exception {
        return serverIds(ids, Kind.PROMPT);
    }

    public void toolsChanged(GatewayRecord gateway, Set<String> serverIds) throws Exception {
        publish(NotificationEventType.TOOLS_LIST_CHANGED, gateway, serverIds);
    }

    public void resourcesChanged(GatewayRecord gateway, Set<String> serverIds) throws Exception {
        publish(NotificationEventType.RESOURCES_LIST_CHANGED, gateway, serverIds);
    }

    public void promptsChanged(GatewayRecord gateway, Set<String> serverIds) throws Exception {
        publish(NotificationEventType.PROMPTS_LIST_CHANGED, gateway, serverIds);
    }

    /** Publish a locally-authored Tool change in the global catalog view. */
    public void localToolChanged(LocalToolRecord tool) throws Exception {
        publishLocal(
                NotificationEventType.TOOLS_LIST_CHANGED,
                tool.visibility(),
                tool.teamId(),
                tool.ownerId(),
                tool.id(),
                tool.name(),
                serverIdsForTools(Set.of(tool.id())));
    }

    /** Publish a locally-authored Resource change in the global catalog view. */
    public void localResourceChanged(LocalResourceRecord resource) throws Exception {
        publishLocal(
                NotificationEventType.RESOURCES_LIST_CHANGED,
                resource.visibility(),
                resource.teamId(),
                resource.ownerId(),
                resource.id(),
                resource.uri(),
                serverIdsForResources(Set.of(resource.id())));
    }

    /** Publish a locally-authored Prompt change in the global catalog view. */
    public void localPromptChanged(LocalPromptRecord prompt) throws Exception {
        publishLocal(
                NotificationEventType.PROMPTS_LIST_CHANGED,
                prompt.visibility(),
                prompt.teamId(),
                prompt.ownerId(),
                prompt.id(),
                prompt.name(),
                serverIdsForPrompts(Set.of(prompt.id())));
    }

    /** Publish an A2A Agent change as an MCP Tool catalog invalidation. */
    public void a2aAgentChanged(A2AAgentRecord agent) throws Exception {
        publishLocal(
                NotificationEventType.TOOLS_LIST_CHANGED,
                agent.visibility(),
                agent.teamId(),
                agent.ownerId(),
                agent.id(),
                agent.name(),
                serverIdsForA2AAgents(Set.of(agent.id())));
    }

    /** Publish a gRPC service/reflection change as an MCP Tool catalog invalidation. */
    public void grpcServiceChanged(GrpcServiceRecord service) throws Exception {
        publishLocal(
                NotificationEventType.TOOLS_LIST_CHANGED,
                service.visibility(),
                service.teamId(),
                service.ownerId(),
                service.id(),
                service.name(),
                serverIdsForGrpcServices(Set.of(service.id())));
    }

    public Set<String> serverIdsForA2AAgents(Set<String> ids) throws Exception {
        return serverIds(ids, Kind.A2A);
    }

    public Set<String> serverIdsForGrpcServices(Set<String> ids) throws Exception {
        return serverIds(ids, Kind.GRPC);
    }

    public void publishGatewayImpact(GatewayRecord gateway, GatewayImpact impact) throws Exception {
        Exception failure = null;
        if (!impact.toolIds().isEmpty()) {
            try {
                toolsChanged(gateway, impact.toolServerIds());
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/subscriptions/RegistryChangePublisher.java:153", e);
                failure = appendFailure(failure, e);
            }
        }
        if (!impact.resourceIds().isEmpty()) {
            try {
                resourcesChanged(gateway, impact.resourceServerIds());
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/subscriptions/RegistryChangePublisher.java:162", e);
                failure = appendFailure(failure, e);
            }
        }
        if (!impact.promptIds().isEmpty()) {
            try {
                promptsChanged(gateway, impact.promptServerIds());
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/subscriptions/RegistryChangePublisher.java:171", e);
                failure = appendFailure(failure, e);
            }
        }
        if (failure != null) throw failure;
    }

    /**
     * A successful Gateway delete is serialized against refresh and Server association persistence, but child rows
     * are gone by the time management code can observe the committed result. Publish a safe catalog-wide
     * invalidation for all three federated list kinds so a refresh that committed immediately before the delete
     * cannot leave subscribers with a stale final addition. Successful delete guarantees no Server associations.
     */
    public void publishGatewayRemoval(GatewayRecord gateway) throws Exception {
        Exception failure = null;
        try {
            toolsChanged(gateway, Set.of());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/subscriptions/RegistryChangePublisher.java:190", e);
            failure = appendFailure(failure, e);
        }
        try {
            resourcesChanged(gateway, Set.of());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/subscriptions/RegistryChangePublisher.java:197", e);
            failure = appendFailure(failure, e);
        }
        try {
            promptsChanged(gateway, Set.of());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/subscriptions/RegistryChangePublisher.java:204", e);
            failure = appendFailure(failure, e);
        }
        if (failure != null) throw failure;
    }

    private static Exception appendFailure(Exception first, Exception next) {
        if (first == null) return next;
        first.addSuppressed(next);
        return first;
    }

    /** Publish a change that exists only in one Virtual Server's association view. */
    public void serverToolsChanged(ServerRecord server) throws Exception {
        publishServer(NotificationEventType.TOOLS_LIST_CHANGED, server);
    }

    public void serverResourcesChanged(ServerRecord server) throws Exception {
        publishServer(NotificationEventType.RESOURCES_LIST_CHANGED, server);
    }

    public void serverPromptsChanged(ServerRecord server) throws Exception {
        publishServer(NotificationEventType.PROMPTS_LIST_CHANGED, server);
    }

    private void publish(NotificationEventType type, GatewayRecord gateway, Set<String> serverIds) throws Exception {
        journal.publish(new NotificationEventDraft(
                type,
                type.defaultPermission(),
                gateway.visibility(),
                gateway.teamId(),
                gateway.ownerId(),
                null,
                gateway.id(),
                null,
                null,
                serverIds,
                null,
                System.currentTimeMillis()));
    }

    private void publishServer(NotificationEventType type, ServerRecord server) throws Exception {
        journal.publish(new NotificationEventDraft(
                type,
                type.defaultPermission(),
                server.visibility(),
                server.teamId(),
                server.ownerId(),
                null,
                null,
                null,
                null,
                Set.of(server.id()),
                null,
                System.currentTimeMillis()));
    }

    private void publishLocal(
            NotificationEventType type,
            icu.funkye.clever.registry.Visibility visibility,
            String teamId,
            String ownerId,
            String entityId,
            String entityKey,
            Set<String> serverIds)
            throws Exception {
        journal.publish(new NotificationEventDraft(
                type,
                type.defaultPermission(),
                visibility,
                teamId,
                ownerId,
                null,
                null,
                entityId,
                entityKey,
                serverIds,
                null,
                System.currentTimeMillis()));
    }

    private Set<String> serverIds(Set<String> ids, Kind kind) throws Exception {
        if (ids == null || ids.isEmpty()) return Set.of();
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (ServerRecord server : servers.list()) {
            Set<String> associated =
                    switch (kind) {
                        case TOOL -> server.toolIds();
                        case RESOURCE -> server.resourceIds();
                        case PROMPT -> server.promptIds();
                        case A2A -> server.a2aAgentIds();
                        case GRPC -> server.grpcServiceIds();
                    };
            for (String id : ids) {
                if (associated.contains(id)) {
                    result.add(server.id());
                    break;
                }
            }
        }
        return Set.copyOf(result);
    }

    private enum Kind {
        TOOL,
        RESOURCE,
        PROMPT,
        A2A,
        GRPC
    }

    public record GatewayImpact(
            Set<String> toolIds,
            Set<String> resourceIds,
            Set<String> promptIds,
            Set<String> toolServerIds,
            Set<String> resourceServerIds,
            Set<String> promptServerIds) {
        public GatewayImpact {
            toolIds = Set.copyOf(toolIds);
            resourceIds = Set.copyOf(resourceIds);
            promptIds = Set.copyOf(promptIds);
            toolServerIds = Set.copyOf(toolServerIds);
            resourceServerIds = Set.copyOf(resourceServerIds);
            promptServerIds = Set.copyOf(promptServerIds);
        }
    }
}
