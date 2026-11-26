package icu.funkye.clever.mcp;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.*;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskStore;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class Layer1PrivateVisibilityMcpE2ETest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void adminMcpListingAndResolutionHideOtherOwnersPrivateTool() throws Exception {
        ToolRecord publicTool = tool("public", Visibility.PUBLIC, null, "bob");
        ToolRecord teamTool = tool("team", Visibility.TEAM, "team-secret", "bob");
        ToolRecord ownPrivate = tool("own-private", Visibility.PRIVATE, null, "admin");
        ToolRecord otherPrivate = tool("other-private", Visibility.PRIVATE, null, "bob");
        RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                new FixedRegistry(List.of(publicTool, teamTool, ownPrivate, otherPrivate)), null, disabledTasks());
        Principal admin = new Principal("admin", CredentialType.SESSION, Set.of("*"), Set.of(), true);
        GatewayRequest request = request(admin);

        var names = new ArrayList<String>();
        service.listTools(request).forEach(n -> names.add(n.path("name").asText()));
        assertThat(names)
                .containsExactlyInAnyOrder("public", "team", "own-private")
                .doesNotContain("other-private");

        ObjectNode params = JSON.createObjectNode();
        params.set("arguments", JSON.createObjectNode());
        assertThatThrownBy(() -> service.callTool("other-private", params, request))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unknown tool");
    }

    private static ToolRecord tool(String name, Visibility visibility, String teamId, String ownerId) {
        return new ToolRecord(
                "id-" + name,
                "g1",
                name,
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                JSON.createObjectNode(),
                true,
                visibility,
                teamId,
                ownerId,
                1,
                1,
                0);
    }

    private static GatewayRequest request(Principal principal) {
        return new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], new InetSocketAddress("127.0.0.1", 1234))
                .withPrincipal(principal);
    }

    private static TaskStore disabledTasks() {
        return new TaskStore() {
            @Override
            public boolean available() {
                return false;
            }

            @Override
            public TaskBinding create(TaskBinding value) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Optional<TaskBinding> get(String id) {
                return Optional.empty();
            }

            @Override
            public boolean delete(String id) {
                return false;
            }

            @Override
            public boolean acquirePollLease(String id, String owner, long leaseUntil, long now) {
                return false;
            }

            @Override
            public void updateRuntimeHints(String id, Long expiresAt, Long pollIntervalMs, long now) {}

            @Override
            public void completePoll(String id, String owner, Long nextPollAt, long now) {}

            @Override
            public void failPoll(String id, String owner, Long nextPollAt, long now) {}

            @Override
            public void updateStatusFingerprint(String id, String fingerprint, long now) {}
        };
    }

    private static final class FixedRegistry implements RegistryStore {
        private final List<ToolRecord> tools;

        FixedRegistry(List<ToolRecord> tools) {
            this.tools = List.copyOf(tools);
        }

        @Override
        public List<GatewayRecord> listGateways() {
            return List.of(new GatewayRecord(
                    "g1",
                    "g",
                    "http://example.test/mcp",
                    "streamable-http",
                    "open",
                    null,
                    true,
                    Visibility.PUBLIC,
                    null,
                    "system",
                    Map.of(),
                    List.of(),
                    1,
                    1,
                    0,
                    tools.size(),
                    0,
                    0));
        }

        @Override
        public Optional<GatewayRecord> getGateway(String id) {
            return listGateways().stream().filter(g -> g.id().equals(id)).findFirst();
        }

        @Override
        public GatewayRecord createGateway(GatewayRecord v) {
            throw new UnsupportedOperationException();
        }

        @Override
        public GatewayRecord updateGateway(GatewayRecord v) {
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
            return tools;
        }

        @Override
        public List<ToolRecord> listTools(boolean includeInactive) {
            return tools;
        }

        @Override
        public Optional<ToolRecord> getTool(String id) {
            return tools.stream().filter(t -> t.id().equals(id)).findFirst();
        }

        @Override
        public List<ResourceRecord> listResources() {
            return List.of();
        }

        @Override
        public List<ResourceRecord> listResources(boolean includeInactive) {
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
        public List<PromptRecord> listPrompts(boolean includeInactive) {
            return List.of();
        }

        @Override
        public Optional<PromptRecord> getPrompt(String id) {
            return Optional.empty();
        }

        @Override
        public List<ToolRecord> findToolsByName(String name) {
            return tools.stream().filter(t -> t.name().equals(name)).toList();
        }

        @Override
        public List<ResourceRecord> findResourcesByUri(String uri) {
            return List.of();
        }

        @Override
        public List<PromptRecord> findPromptsByName(String name) {
            return List.of();
        }
    }
}
