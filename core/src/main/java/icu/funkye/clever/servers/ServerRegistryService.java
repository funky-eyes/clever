package icu.funkye.clever.servers;

import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.a2a.A2AAgentStore;
import icu.funkye.clever.auth.ManagementSessionFence;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.grpc.GrpcServiceStore;
import icu.funkye.clever.localcatalog.LocalCatalogStore;
import icu.funkye.clever.localcatalog.LocalPromptRecord;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.localcatalog.LocalToolRecord;
import icu.funkye.clever.persistence.jdbc.JdbcServerStore;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Validates virtual-server associations without coupling Server storage to one concrete catalog provider.
 *
 * <p>Federated Gateway snapshots and locally-authored entities are resolved through their own store boundaries.
 * The persisted Server association therefore contains only the protocol entity id; adding another catalog provider
 * does not require another Server table/foreign-key tree.</p>
 */
public final class ServerRegistryService {
    private final ServerStore servers;
    private final RegistryStore registry;
    private final LocalCatalogStore localCatalog;
    private final A2AAgentStore a2aAgents;
    private final GrpcServiceStore grpcServices;

    public ServerRegistryService(ServerStore servers, RegistryStore registry) {
        this(servers, registry, null, null, null);
    }

    public ServerRegistryService(ServerStore servers, RegistryStore registry, LocalCatalogStore localCatalog) {
        this(servers, registry, localCatalog, null, null);
    }

    public ServerRegistryService(
            ServerStore servers, RegistryStore registry, LocalCatalogStore localCatalog, A2AAgentStore a2aAgents) {
        this(servers, registry, localCatalog, a2aAgents, null);
    }

    public ServerRegistryService(
            ServerStore servers,
            RegistryStore registry,
            LocalCatalogStore localCatalog,
            A2AAgentStore a2aAgents,
            GrpcServiceStore grpcServices) {
        this.servers = servers;
        this.registry = registry;
        this.localCatalog = localCatalog;
        this.a2aAgents = a2aAgents;
        this.grpcServices = grpcServices;
    }

    public ServerRecord create(ServerRecord candidate, Principal caller) throws Exception {
        List<ServerAssociationSnapshot> snapshots = validate(candidate, caller, "servers.create");
        return servers.create(candidate, snapshots);
    }

    public ServerRecord update(ServerRecord candidate, Principal caller) throws Exception {
        ServerRecord existing = servers.get(candidate.id())
                .orElseThrow(() -> new IllegalArgumentException("Unknown server id: " + candidate.id()));

        // Authorize against the persisted scope before considering caller-supplied target fields.
        PermissionPolicy.requireForTarget(
                caller, "servers.update", existing.visibility(), existing.teamId(), existing.ownerId());

        List<ServerAssociationSnapshot> snapshots = validate(candidate, caller, "servers.update");
        return servers.update(candidate, snapshots);
    }

    /** Change exactly one association; invisible associations are never reconstructed from a projection. */
    public long changeAssociation(
            ServerRecord existing,
            Principal caller,
            ManagementSessionFence session,
            ServerAssociationSnapshot.EntityType type,
            String id,
            boolean add)
            throws Exception {
        PermissionPolicy.requireForTarget(
                caller, "servers.update", existing.visibility(), existing.teamId(), existing.ownerId());
        if (!sharesAssociationAuthority(servers, type))
            throw new UnsupportedOperationException("Transactional association authority unavailable");
        ScopedEntity child = (switch (type) {
                    case TOOL -> toolScope(id);
                    case RESOURCE -> resourceScope(id);
                    case PROMPT -> promptScope(id);
                    case A2A -> a2aScope(id);
                    case GRPC -> grpcScope(id);
                })
                .orElseThrow(() -> new IllegalArgumentException("Associated entity unavailable"));
        String permission =
                switch (type) {
                    case TOOL -> "tools.read";
                    case RESOURCE -> "resources.read";
                    case PROMPT -> "prompts.read";
                    case A2A -> "a2a.read";
                    case GRPC -> "grpc.read";
                };
        if (!PermissionPolicy.can(caller, permission, child.visibility(), child.teamId(), child.ownerId()))
            throw new IllegalArgumentException("Associated entity unavailable");
        if (add) validateChild(existing, caller, permission, child, "entity", id);
        return servers.changeAssociation(existing, child.snapshot(), add, session);
    }

    /** Reject mixed or disguised storage authorities for the transactional delta path. */
    public boolean sharesAssociationAuthority(ServerStore expected, ServerAssociationSnapshot.EntityType type) {
        if (servers != expected || !(expected instanceof JdbcServerStore jdbc)) return false;
        return switch (type) {
            case A2A -> jdbc.sharesDataSource(a2aAgents);
            case GRPC -> jdbc.sharesDataSource(grpcServices);
            case TOOL, RESOURCE, PROMPT -> jdbc.sharesDataSource(registry) && jdbc.sharesDataSource(localCatalog);
        };
    }

    private List<ServerAssociationSnapshot> validate(ServerRecord server, Principal caller, String permission)
            throws Exception {
        validateScope(server.visibility(), server.teamId(), server.ownerId());
        validateUniqueName(server);
        PermissionPolicy.requireForTarget(caller, permission, server.visibility(), server.teamId(), server.ownerId());
        ArrayList<ServerAssociationSnapshot> snapshots = new ArrayList<>();
        for (String id : server.toolIds()) {
            ScopedEntity child =
                    toolScope(id).orElseThrow(() -> new IllegalArgumentException("Unknown tool id: " + id));
            validateChild(server, caller, "tools.read", child, "tool", id);
            snapshots.add(child.snapshot());
        }
        for (String id : server.resourceIds()) {
            ScopedEntity child =
                    resourceScope(id).orElseThrow(() -> new IllegalArgumentException("Unknown resource id: " + id));
            validateChild(server, caller, "resources.read", child, "resource", id);
            snapshots.add(child.snapshot());
        }
        for (String id : server.promptIds()) {
            ScopedEntity child =
                    promptScope(id).orElseThrow(() -> new IllegalArgumentException("Unknown prompt id: " + id));
            validateChild(server, caller, "prompts.read", child, "prompt", id);
            snapshots.add(child.snapshot());
        }
        for (String id : server.a2aAgentIds()) {
            ScopedEntity child =
                    a2aScope(id).orElseThrow(() -> new IllegalArgumentException("Unknown A2A agent id: " + id));
            validateChild(server, caller, "a2a.read", child, "A2A agent", id);
            snapshots.add(child.snapshot());
        }
        for (String id : server.grpcServiceIds()) {
            ScopedEntity child =
                    grpcScope(id).orElseThrow(() -> new IllegalArgumentException("Unknown gRPC service id: " + id));
            validateChild(server, caller, "grpc.read", child, "gRPC service", id);
            snapshots.add(child.snapshot());
        }
        return List.copyOf(snapshots);
    }

    private void validateUniqueName(ServerRecord candidate) throws Exception {
        for (ServerRecord existing : servers.list()) {
            if (existing.id().equals(candidate.id()) || !existing.name().equals(candidate.name())) continue;
            boolean conflict = candidate.visibility() == Visibility.PUBLIC
                    || existing.visibility() == Visibility.PUBLIC
                    || (candidate.visibility() == Visibility.TEAM
                            && existing.visibility() == Visibility.TEAM
                            && java.util.Objects.equals(candidate.teamId(), existing.teamId()))
                    || (candidate.visibility() == Visibility.PRIVATE
                            && existing.visibility() == Visibility.PRIVATE
                            && java.util.Objects.equals(candidate.ownerId(), existing.ownerId()));
            if (conflict)
                throw new IllegalArgumentException(
                        "Server name already exists in the target visibility scope: " + candidate.name());
        }
    }

    public Set<String> visibleToolIds(ServerRecord server, Principal caller) throws Exception {
        return visibleIds(server.toolIds(), caller, "tools.read", EntityKind.TOOL);
    }

    public Set<String> visibleResourceIds(ServerRecord server, Principal caller) throws Exception {
        return visibleIds(server.resourceIds(), caller, "resources.read", EntityKind.RESOURCE);
    }

    public Set<String> visiblePromptIds(ServerRecord server, Principal caller) throws Exception {
        return visibleIds(server.promptIds(), caller, "prompts.read", EntityKind.PROMPT);
    }

    public Set<String> visibleA2AAgentIds(ServerRecord server, Principal caller) throws Exception {
        return visibleIds(server.a2aAgentIds(), caller, "a2a.read", EntityKind.A2A);
    }

    public Set<String> visibleGrpcServiceIds(ServerRecord server, Principal caller) throws Exception {
        return visibleIds(server.grpcServiceIds(), caller, "grpc.read", EntityKind.GRPC);
    }

    private Set<String> visibleIds(Set<String> ids, Principal caller, String permission, EntityKind kind)
            throws Exception {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (String id : ids) {
            Optional<ScopedEntity> child =
                    switch (kind) {
                        case TOOL -> toolScope(id);
                        case RESOURCE -> resourceScope(id);
                        case PROMPT -> promptScope(id);
                        case A2A -> a2aScope(id);
                        case GRPC -> grpcScope(id);
                    };
            if (child.isPresent()
                    && PermissionPolicy.can(
                            caller,
                            permission,
                            child.get().visibility(),
                            child.get().teamId(),
                            child.get().ownerId())) {
                result.add(id);
            }
        }
        return Set.copyOf(result);
    }

    private Optional<ScopedEntity> toolScope(String id) throws Exception {
        Optional<ToolRecord> federated = registry.getTool(id).filter(ToolRecord::enabled);
        if (federated.isPresent() && !gatewayEnabled(federated.get().gatewayId())) federated = Optional.empty();
        Optional<LocalToolRecord> local = localCatalog == null
                ? Optional.empty()
                : localCatalog.getTool(id).filter(LocalToolRecord::enabled);
        rejectAmbiguousProviderId("tool", id, federated.isPresent(), local.isPresent());
        if (federated.isPresent()) {
            ToolRecord value = federated.get();
            return Optional.of(new ScopedEntity(
                    value.visibility(),
                    value.teamId(),
                    value.ownerId(),
                    snapshot(
                            ServerAssociationSnapshot.EntityType.TOOL,
                            id,
                            ServerAssociationSnapshot.Provider.FEDERATED,
                            value.version(),
                            value.visibility(),
                            value.teamId(),
                            value.ownerId(),
                            value.gatewayId())));
        }
        return local.map(value -> new ScopedEntity(
                value.visibility(),
                value.teamId(),
                value.ownerId(),
                snapshot(
                        ServerAssociationSnapshot.EntityType.TOOL,
                        id,
                        ServerAssociationSnapshot.Provider.LOCAL,
                        value.version(),
                        value.visibility(),
                        value.teamId(),
                        value.ownerId())));
    }

    private Optional<ScopedEntity> resourceScope(String id) throws Exception {
        Optional<ResourceRecord> federated = registry.getResource(id).filter(ResourceRecord::enabled);
        if (federated.isPresent() && !gatewayEnabled(federated.get().gatewayId())) federated = Optional.empty();
        Optional<LocalResourceRecord> local = localCatalog == null
                ? Optional.empty()
                : localCatalog.getResource(id).filter(LocalResourceRecord::enabled);
        rejectAmbiguousProviderId("resource", id, federated.isPresent(), local.isPresent());
        if (federated.isPresent()) {
            ResourceRecord value = federated.get();
            return Optional.of(new ScopedEntity(
                    value.visibility(),
                    value.teamId(),
                    value.ownerId(),
                    snapshot(
                            ServerAssociationSnapshot.EntityType.RESOURCE,
                            id,
                            ServerAssociationSnapshot.Provider.FEDERATED,
                            value.version(),
                            value.visibility(),
                            value.teamId(),
                            value.ownerId(),
                            value.gatewayId())));
        }
        return local.map(value -> new ScopedEntity(
                value.visibility(),
                value.teamId(),
                value.ownerId(),
                snapshot(
                        ServerAssociationSnapshot.EntityType.RESOURCE,
                        id,
                        ServerAssociationSnapshot.Provider.LOCAL,
                        value.version(),
                        value.visibility(),
                        value.teamId(),
                        value.ownerId())));
    }

    private Optional<ScopedEntity> promptScope(String id) throws Exception {
        Optional<PromptRecord> federated = registry.getPrompt(id).filter(PromptRecord::enabled);
        if (federated.isPresent() && !gatewayEnabled(federated.get().gatewayId())) federated = Optional.empty();
        Optional<LocalPromptRecord> local = localCatalog == null
                ? Optional.empty()
                : localCatalog.getPrompt(id).filter(LocalPromptRecord::enabled);
        rejectAmbiguousProviderId("prompt", id, federated.isPresent(), local.isPresent());
        if (federated.isPresent()) {
            PromptRecord value = federated.get();
            return Optional.of(new ScopedEntity(
                    value.visibility(),
                    value.teamId(),
                    value.ownerId(),
                    snapshot(
                            ServerAssociationSnapshot.EntityType.PROMPT,
                            id,
                            ServerAssociationSnapshot.Provider.FEDERATED,
                            value.version(),
                            value.visibility(),
                            value.teamId(),
                            value.ownerId(),
                            value.gatewayId())));
        }
        return local.map(value -> new ScopedEntity(
                value.visibility(),
                value.teamId(),
                value.ownerId(),
                snapshot(
                        ServerAssociationSnapshot.EntityType.PROMPT,
                        id,
                        ServerAssociationSnapshot.Provider.LOCAL,
                        value.version(),
                        value.visibility(),
                        value.teamId(),
                        value.ownerId())));
    }

    private Optional<ScopedEntity> a2aScope(String id) throws Exception {
        if (a2aAgents == null) return Optional.empty();
        Optional<A2AAgentRecord> agent = a2aAgents.get(id).filter(A2AAgentRecord::enabled);
        return agent.map(value -> new ScopedEntity(
                value.visibility(),
                value.teamId(),
                value.ownerId(),
                snapshot(
                        ServerAssociationSnapshot.EntityType.A2A,
                        id,
                        ServerAssociationSnapshot.Provider.A2A,
                        value.version(),
                        value.visibility(),
                        value.teamId(),
                        value.ownerId())));
    }

    private Optional<ScopedEntity> grpcScope(String id) throws Exception {
        if (grpcServices == null) return Optional.empty();
        Optional<GrpcServiceRecord> service = grpcServices.get(id).filter(GrpcServiceRecord::enabled);
        return service.map(value -> new ScopedEntity(
                value.visibility(),
                value.teamId(),
                value.ownerId(),
                snapshot(
                        ServerAssociationSnapshot.EntityType.GRPC,
                        id,
                        ServerAssociationSnapshot.Provider.GRPC,
                        value.version(),
                        value.visibility(),
                        value.teamId(),
                        value.ownerId())));
    }

    private boolean gatewayEnabled(String gatewayId) throws Exception {
        return registry.getGateway(gatewayId).map(GatewayRecord::enabled).orElse(false);
    }

    private static void rejectAmbiguousProviderId(String type, String id, boolean federated, boolean local) {
        if (federated && local) {
            throw new IllegalStateException(
                    "Ambiguous " + type + " id is supplied by multiple catalog providers: " + id);
        }
    }

    private static void validateChild(
            ServerRecord server, Principal caller, String permission, ScopedEntity child, String type, String id)
            throws Exception {
        if (!PermissionPolicy.can(caller, permission, child.visibility(), child.teamId(), child.ownerId())) {
            throw new IllegalArgumentException("Cannot associate inaccessible " + type + ": " + id);
        }
        boolean contained = ServerAssociationPolicy.audienceContained(
                server.visibility(),
                server.teamId(),
                server.ownerId(),
                child.visibility(),
                child.teamId(),
                child.ownerId(),
                (teamId, userId) -> userId.equals(caller.subject())
                        && caller.teams() != null
                        && caller.teams().contains(teamId));
        if (!contained) {
            throw new IllegalArgumentException("Server visibility would broaden associated " + type + ": " + id);
        }
    }

    public static void validateScope(Visibility visibility, String teamId, String ownerId) {
        if (visibility == Visibility.TEAM && (teamId == null || teamId.isBlank())) {
            throw new IllegalArgumentException("team_id is required for team visibility");
        }
        if (visibility == Visibility.PRIVATE && (ownerId == null || ownerId.isBlank())) {
            throw new IllegalArgumentException("owner_id is required for private visibility");
        }
    }

    public static Set<String> stringSet(Iterable<String> values) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (String value : values) if (value != null && !value.isBlank()) result.add(value);
        return Set.copyOf(result);
    }

    private static ServerAssociationSnapshot snapshot(
            ServerAssociationSnapshot.EntityType type,
            String id,
            ServerAssociationSnapshot.Provider provider,
            long version,
            Visibility visibility,
            String teamId,
            String ownerId) {
        return snapshot(type, id, provider, version, visibility, teamId, ownerId, null);
    }

    private static ServerAssociationSnapshot snapshot(
            ServerAssociationSnapshot.EntityType type,
            String id,
            ServerAssociationSnapshot.Provider provider,
            long version,
            Visibility visibility,
            String teamId,
            String ownerId,
            String gatewayId) {
        return new ServerAssociationSnapshot(type, id, provider, version, visibility, teamId, ownerId, gatewayId);
    }

    private enum EntityKind {
        TOOL,
        RESOURCE,
        PROMPT,
        A2A,
        GRPC
    }

    private record ScopedEntity(
            Visibility visibility, String teamId, String ownerId, ServerAssociationSnapshot snapshot) {}
}
