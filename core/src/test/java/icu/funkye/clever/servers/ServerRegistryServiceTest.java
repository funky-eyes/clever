package icu.funkye.clever.servers;

import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.a2a.A2AAgentStore;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.grpc.GrpcDiscoverySnapshot;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.grpc.GrpcServiceStore;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ServerRegistryServiceTest {
    @Test
    void createCarriesAuthorizedToolSnapshotIntoStore() throws Exception {
        ToolRecord tool = new ToolRecord(
                "tool-1",
                "gateway-1",
                "tool",
                null,
                null,
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                "owner-a",
                1L,
                2L,
                7L);
        InMemoryServerStore servers = new InMemoryServerStore(null);
        ServerRegistryService service = new ServerRegistryService(servers, new EmptyRegistryStore(tool));

        ServerRecord created = service.create(
                new ServerRecord(
                        "server-1",
                        "server",
                        null,
                        null,
                        List.of(),
                        true,
                        Visibility.PUBLIC,
                        null,
                        "owner-a",
                        Set.of(tool.id()),
                        Set.of(),
                        Set.of(),
                        1L,
                        2L,
                        0L),
                Principal.bootstrap());

        assertThat(created.id()).isEqualTo("server-1");
        assertThat(servers.associationSnapshots)
                .containsExactly(new ServerAssociationSnapshot(
                        ServerAssociationSnapshot.EntityType.TOOL,
                        tool.id(),
                        ServerAssociationSnapshot.Provider.FEDERATED,
                        tool.version(),
                        tool.visibility(),
                        tool.teamId(),
                        tool.ownerId(),
                        tool.gatewayId()));
    }

    @Test
    void createCarriesAuthorizedA2AAndGrpcSnapshotsIntoStore() throws Exception {
        A2AAgentRecord a2a = new A2AAgentRecord(
                "a2a-1",
                "agent",
                "https://example.com/a2a",
                "jsonrpc",
                "1.0",
                null,
                List.of(),
                "open",
                null,
                List.of(),
                null,
                true,
                Visibility.PUBLIC,
                null,
                "owner-a",
                1L,
                2L,
                5L);
        GrpcServiceRecord grpc = new GrpcServiceRecord(
                "grpc-1",
                "grpc",
                "dns:///grpc.example.com:443",
                null,
                true,
                true,
                null,
                null,
                null,
                List.of(),
                1000L,
                1024L,
                true,
                Visibility.PUBLIC,
                null,
                "owner-a",
                1L,
                2L,
                9L);

        InMemoryServerStore servers = new InMemoryServerStore(null);
        ServerRegistryService service = new ServerRegistryService(
                servers, new EmptyRegistryStore(), null, new FixedA2AAgentStore(a2a), new FixedGrpcServiceStore(grpc));

        ServerRecord created = service.create(
                new ServerRecord(
                        "server-a2a-grpc",
                        "server-a2a-grpc",
                        null,
                        null,
                        List.of(),
                        true,
                        Visibility.PUBLIC,
                        null,
                        "owner-a",
                        Set.of(),
                        Set.of(),
                        Set.of(),
                        Set.of(a2a.id()),
                        Set.of(grpc.id()),
                        1L,
                        2L,
                        0L),
                Principal.bootstrap());

        assertThat(created.id()).isEqualTo("server-a2a-grpc");
        assertThat(servers.associationSnapshots)
                .containsExactlyInAnyOrder(
                        new ServerAssociationSnapshot(
                                ServerAssociationSnapshot.EntityType.A2A,
                                a2a.id(),
                                ServerAssociationSnapshot.Provider.A2A,
                                a2a.version(),
                                a2a.visibility(),
                                a2a.teamId(),
                                a2a.ownerId()),
                        new ServerAssociationSnapshot(
                                ServerAssociationSnapshot.EntityType.GRPC,
                                grpc.id(),
                                ServerAssociationSnapshot.Provider.GRPC,
                                grpc.version(),
                                grpc.visibility(),
                                grpc.teamId(),
                                grpc.ownerId()));
    }

    @Test
    void createRejectsFederatedAssociationFromDisabledGateway() {
        ToolRecord tool = new ToolRecord(
                "tool-disabled-gateway",
                "gateway-off",
                "disabled-gateway-tool",
                null,
                null,
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                "owner-a",
                1L,
                2L,
                8L);
        InMemoryServerStore servers = new InMemoryServerStore(null);
        ServerRegistryService service = new ServerRegistryService(servers, new EmptyRegistryStore(tool, false));

        ServerRecord candidate = new ServerRecord(
                "server-disabled-gateway",
                "server-disabled-gateway",
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                "owner-a",
                Set.of(tool.id()),
                Set.of(),
                Set.of(),
                1L,
                2L,
                0L);

        assertThatThrownBy(() -> service.create(candidate, Principal.bootstrap()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown tool id: " + tool.id());
        assertThat(servers.get(candidate.id())).isEmpty();
    }

    @Test
    void createRejectsDisabledFederatedTombstoneAssociation() {
        ToolRecord tombstone = new ToolRecord(
                "tool-disabled",
                "gateway-1",
                "disabled",
                null,
                null,
                null,
                null,
                null,
                false,
                Visibility.PUBLIC,
                null,
                "owner-a",
                1L,
                2L,
                8L);
        InMemoryServerStore servers = new InMemoryServerStore(null);
        ServerRegistryService service = new ServerRegistryService(servers, new EmptyRegistryStore(tombstone));

        ServerRecord candidate = new ServerRecord(
                "server-disabled",
                "server-disabled",
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                "owner-a",
                Set.of(tombstone.id()),
                Set.of(),
                Set.of(),
                1L,
                2L,
                0L);

        assertThatThrownBy(() -> service.create(candidate, Principal.bootstrap()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown tool id: " + tombstone.id());
        assertThat(servers.get(candidate.id())).isEmpty();
    }

    @Test
    void disabledGatewayHidesExistingFederatedAssociationFromVisibleProjection() throws Exception {
        ToolRecord tool = new ToolRecord(
                "tool-existing-disabled-gateway",
                "gateway-off-existing",
                "existing-disabled-gateway-tool",
                null,
                null,
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                "owner-a",
                1L,
                2L,
                8L);
        ServerRecord existing = new ServerRecord(
                "server-existing-disabled-gateway",
                "server-existing-disabled-gateway",
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                "owner-a",
                Set.of(tool.id()),
                Set.of(),
                Set.of(),
                1L,
                2L,
                0L);
        ServerRegistryService service =
                new ServerRegistryService(new InMemoryServerStore(existing), new EmptyRegistryStore(tool, false));

        assertThat(service.visibleToolIds(existing, Principal.bootstrap())).isEmpty();
    }

    @Test
    void updateAuthorizesAgainstPersistedScopeBeforeCandidateScope() {
        ServerRecord persisted = server("server-1", Visibility.TEAM, "team-a", "owner-a", 7);
        ServerRecord attackerSupplied = server("server-1", Visibility.TEAM, "team-b", "attacker", 7);
        InMemoryServerStore servers = new InMemoryServerStore(persisted);
        ServerRegistryService service = new ServerRegistryService(servers, new EmptyRegistryStore());
        Principal caller = new Principal(
                "attacker",
                CredentialType.SESSION,
                Set.of(),
                Map.of("team-b", Set.of("servers.update")),
                Set.of("team-b"),
                false);

        assertThatThrownBy(() -> service.update(attackerSupplied, caller))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("outside the credential team scope");
    }

    private static ServerRecord server(String id, Visibility visibility, String teamId, String ownerId, long version) {
        return new ServerRecord(
                id,
                "server",
                null,
                null,
                List.of(),
                true,
                visibility,
                teamId,
                ownerId,
                Set.of(),
                Set.of(),
                Set.of(),
                1,
                2,
                version);
    }

    private static final class InMemoryServerStore implements ServerStore {
        private ServerRecord value;
        private List<ServerAssociationSnapshot> associationSnapshots = List.of();

        private InMemoryServerStore(ServerRecord value) {
            this.value = value;
        }

        @Override
        public List<ServerRecord> list() {
            return value == null ? List.of() : List.of(value);
        }

        @Override
        public Optional<ServerRecord> get(String id) {
            return value != null && value.id().equals(id) ? Optional.of(value) : Optional.empty();
        }

        @Override
        public ServerRecord create(ServerRecord server) {
            value = server;
            return server;
        }

        @Override
        public ServerRecord create(ServerRecord server, List<ServerAssociationSnapshot> snapshots) {
            associationSnapshots = List.copyOf(snapshots);
            return create(server);
        }

        @Override
        public ServerRecord update(ServerRecord server) {
            value = server;
            return server;
        }

        @Override
        public ServerRecord update(ServerRecord server, List<ServerAssociationSnapshot> snapshots) {
            associationSnapshots = List.copyOf(snapshots);
            return update(server);
        }

        @Override
        public boolean delete(String id) {
            return false;
        }
    }

    private static final class FixedA2AAgentStore implements A2AAgentStore {
        private final A2AAgentRecord value;

        private FixedA2AAgentStore(A2AAgentRecord value) {
            this.value = value;
        }

        @Override
        public List<A2AAgentRecord> list(boolean includeInactive) {
            return List.of(value);
        }

        @Override
        public Optional<A2AAgentRecord> get(String id) {
            return value.id().equals(id) ? Optional.of(value) : Optional.empty();
        }

        @Override
        public Optional<A2AAgentRecord> findByName(String name) {
            return value.name().equals(name) ? Optional.of(value) : Optional.empty();
        }

        @Override
        public A2AAgentRecord create(A2AAgentRecord agent) {
            throw new UnsupportedOperationException();
        }

        @Override
        public A2AAgentRecord update(A2AAgentRecord agent, long expectedVersion) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean delete(String id) {
            return false;
        }
    }

    private static final class FixedGrpcServiceStore implements GrpcServiceStore {
        private final GrpcServiceRecord value;

        private FixedGrpcServiceStore(GrpcServiceRecord value) {
            this.value = value;
        }

        @Override
        public List<GrpcServiceRecord> list(boolean includeInactive) {
            return List.of(value);
        }

        @Override
        public Optional<GrpcServiceRecord> get(String id) {
            return value.id().equals(id) ? Optional.of(value) : Optional.empty();
        }

        @Override
        public Optional<GrpcServiceRecord> findByName(String name) {
            return value.name().equals(name) ? Optional.of(value) : Optional.empty();
        }

        @Override
        public GrpcServiceRecord create(GrpcServiceRecord service) {
            throw new UnsupportedOperationException();
        }

        @Override
        public GrpcServiceRecord update(GrpcServiceRecord service, long expectedVersion) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean delete(String id) {
            return false;
        }

        @Override
        public Optional<GrpcDiscoverySnapshot> discovery(String serviceId) {
            return Optional.empty();
        }

        @Override
        public GrpcDiscoverySnapshot saveDiscovery(GrpcDiscoverySnapshot snapshot) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class EmptyRegistryStore implements RegistryStore {
        private final ToolRecord tool;
        private final boolean gatewayEnabled;

        private EmptyRegistryStore() {
            this(null, true);
        }

        private EmptyRegistryStore(ToolRecord tool) {
            this(tool, true);
        }

        private EmptyRegistryStore(ToolRecord tool, boolean gatewayEnabled) {
            this.tool = tool;
            this.gatewayEnabled = gatewayEnabled;
        }

        @Override
        public List<GatewayRecord> listGateways() {
            return tool == null ? List.of() : List.of(gateway(tool.gatewayId()));
        }

        @Override
        public Optional<GatewayRecord> getGateway(String id) {
            return tool != null && tool.gatewayId().equals(id) ? Optional.of(gateway(id)) : Optional.empty();
        }

        @Override
        public icu.funkye.clever.registry.GatewayRecord createGateway(
                icu.funkye.clever.registry.GatewayRecord gateway) {
            throw new UnsupportedOperationException();
        }

        @Override
        public icu.funkye.clever.registry.GatewayRecord updateGateway(
                icu.funkye.clever.registry.GatewayRecord gateway) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean deleteGateway(String id) {
            return false;
        }

        @Override
        public void replaceSnapshot(
                String gatewayId, List<ToolRecord> tools, List<ResourceRecord> resources, List<PromptRecord> prompts) {}

        @Override
        public List<ToolRecord> listTools() {
            return tool == null ? List.of() : List.of(tool);
        }

        @Override
        public List<ToolRecord> listTools(boolean includeInactive) {
            return listTools();
        }

        @Override
        public Optional<ToolRecord> getTool(String id) {
            return tool != null && tool.id().equals(id) ? Optional.of(tool) : Optional.empty();
        }

        @Override
        public List<ResourceRecord> listResources() {
            return List.of();
        }

        @Override
        public Optional<ResourceRecord> getResource(String id) {
            return Optional.empty();
        }

        @Override
        public List<PromptRecord> listPrompts() {
            return List.of();
        }

        @Override
        public Optional<PromptRecord> getPrompt(String id) {
            return Optional.empty();
        }

        @Override
        public List<ResourceRecord> listResources(boolean includeInactive) {
            return List.of();
        }

        @Override
        public List<PromptRecord> listPrompts(boolean includeInactive) {
            return List.of();
        }

        @Override
        public List<ToolRecord> findToolsByName(String name) {
            return List.of();
        }

        @Override
        public List<ResourceRecord> findResourcesByUri(String uri) {
            return List.of();
        }

        @Override
        public List<PromptRecord> findPromptsByName(String name) {
            return List.of();
        }

        private GatewayRecord gateway(String id) {
            return new GatewayRecord(
                    id,
                    id,
                    "https://example.com/mcp",
                    "streamable_http",
                    "open",
                    null,
                    gatewayEnabled,
                    Visibility.PUBLIC,
                    null,
                    "owner-a",
                    Map.of(),
                    List.of(),
                    1L,
                    1L,
                    0L,
                    0,
                    0,
                    0);
        }
    }
}
