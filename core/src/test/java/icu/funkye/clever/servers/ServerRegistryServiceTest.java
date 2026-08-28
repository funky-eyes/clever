package icu.funkye.clever.servers;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ServerRegistryServiceTest {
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
        return new ServerRecord(id, "server", null, null, List.of(), true, visibility, teamId, ownerId,
                Set.of(), Set.of(), Set.of(), 1, 2, version);
    }

    private static final class InMemoryServerStore implements ServerStore {
        private ServerRecord value;
        private InMemoryServerStore(ServerRecord value) { this.value = value; }
        @Override public List<ServerRecord> list() { return List.of(value); }
        @Override public Optional<ServerRecord> get(String id) { return value.id().equals(id) ? Optional.of(value) : Optional.empty(); }
        @Override public ServerRecord create(ServerRecord server) { value = server; return server; }
        @Override public ServerRecord update(ServerRecord server) { value = server; return server; }
        @Override public boolean delete(String id) { return false; }
    }

    private static final class EmptyRegistryStore implements RegistryStore {
        @Override public List<icu.funkye.clever.registry.GatewayRecord> listGateways() { return List.of(); }
        @Override public Optional<icu.funkye.clever.registry.GatewayRecord> getGateway(String id) { return Optional.empty(); }
        @Override public icu.funkye.clever.registry.GatewayRecord createGateway(icu.funkye.clever.registry.GatewayRecord gateway) { throw new UnsupportedOperationException(); }
        @Override public icu.funkye.clever.registry.GatewayRecord updateGateway(icu.funkye.clever.registry.GatewayRecord gateway) { throw new UnsupportedOperationException(); }
        @Override public boolean deleteGateway(String id) { return false; }
        @Override public void replaceSnapshot(String gatewayId, List<ToolRecord> tools, List<ResourceRecord> resources, List<PromptRecord> prompts) { }
        @Override public List<ToolRecord> listTools() { return List.of(); }
        @Override public List<ToolRecord> listTools(boolean includeInactive) { return List.of(); }
        @Override public Optional<ToolRecord> getTool(String id) { return Optional.empty(); }
        @Override public List<ResourceRecord> listResources() { return List.of(); }
        @Override public Optional<ResourceRecord> getResource(String id) { return Optional.empty(); }
        @Override public List<PromptRecord> listPrompts() { return List.of(); }
        @Override public Optional<PromptRecord> getPrompt(String id) { return Optional.empty(); }
        @Override public List<ResourceRecord> listResources(boolean includeInactive) { return List.of(); }
        @Override public List<PromptRecord> listPrompts(boolean includeInactive) { return List.of(); }
        @Override public List<ToolRecord> findToolsByName(String name) { return List.of(); }
        @Override public List<ResourceRecord> findResourcesByUri(String uri) { return List.of(); }
        @Override public List<PromptRecord> findPromptsByName(String name) { return List.of(); }
    }
}
