#!/usr/bin/env python3
from pathlib import Path

root = Path.cwd()
access = root / 'core/src/main/java/icu/funkye/clever/auth/AccessPolicy.java'
text = access.read_text()
old = '''    public static boolean canSee(Principal principal, Visibility visibility, String teamId, String ownerId) {
        if (principal.adminBypass()) return true;
        if (visibility == Visibility.PUBLIC) return true;
        // Empty teams is deliberately public-only, matching ContextForge secure token scoping.
        if (principal.teams() == null || principal.teams().isEmpty()) return false;
        if (visibility == Visibility.TEAM) return teamId != null && principal.teams().contains(teamId);
        return visibility == Visibility.PRIVATE && principal.subject() != null && principal.subject().equals(ownerId);
    }
'''
new = '''    public static boolean canSee(Principal principal, Visibility visibility, String teamId, String ownerId) {
        if (principal == null || visibility == null) return false;
        if (visibility == Visibility.PUBLIC) return true;
        // PRIVATE is an ownership boundary, including for administrative identities. An admin bypass
        // expands control-plane/team visibility but must never reveal another principal's private row.
        if (visibility == Visibility.PRIVATE) {
            return principal.subject() != null && principal.subject().equals(ownerId);
        }
        if (visibility != Visibility.TEAM) return false;
        if (principal.adminBypass()) return true;
        // Empty teams is deliberately public-only, matching ContextForge secure token scoping.
        return teamId != null && principal.teams() != null && principal.teams().contains(teamId);
    }
'''
if old not in text:
    raise SystemExit('AccessPolicy anchor not found')
access.write_text(text.replace(old, new))

auth_test = root / 'core/src/test/java/icu/funkye/clever/auth/Layer1VisibilityPolicyTest.java'
auth_test.write_text(r'''package icu.funkye.clever.auth;

import static org.assertj.core.api.Assertions.assertThat;

import icu.funkye.clever.registry.Visibility;
import java.util.Set;
import org.junit.jupiter.api.Test;

class Layer1VisibilityPolicyTest {
    @Test
    void adminBypassStillCannotReadAnotherOwnersPrivateRow() {
        Principal admin = new Principal("admin", CredentialType.SESSION, Set.of("*"), Set.of(), true);
        assertThat(AccessPolicy.canSee(admin, Visibility.PUBLIC, null, "other")).isTrue();
        assertThat(AccessPolicy.canSee(admin, Visibility.TEAM, "team-x", "other")).isTrue();
        assertThat(AccessPolicy.canSee(admin, Visibility.PRIVATE, null, "admin")).isTrue();
        assertThat(AccessPolicy.canSee(admin, Visibility.PRIVATE, null, "other")).isFalse();

        assertThat(PermissionPolicy.can(admin, "tools.read", Visibility.PUBLIC, null, "other")).isTrue();
        assertThat(PermissionPolicy.can(admin, "tools.read", Visibility.TEAM, "team-x", "other")).isTrue();
        assertThat(PermissionPolicy.can(admin, "tools.read", Visibility.PRIVATE, null, "admin")).isTrue();
        assertThat(PermissionPolicy.can(admin, "tools.read", Visibility.PRIVATE, null, "other")).isFalse();
    }

    @Test
    void scopedIdentitySeesOnlyPublicMatchingTeamAndOwnPrivate() {
        Principal user = new Principal("alice", CredentialType.API_TOKEN, Set.of("tools.read"), Set.of("team-a"), false);
        assertThat(AccessPolicy.canSee(user, Visibility.PUBLIC, null, "other")).isTrue();
        assertThat(AccessPolicy.canSee(user, Visibility.TEAM, "team-a", "other")).isTrue();
        assertThat(AccessPolicy.canSee(user, Visibility.TEAM, "team-b", "other")).isFalse();
        assertThat(AccessPolicy.canSee(user, Visibility.PRIVATE, null, "alice")).isTrue();
        assertThat(AccessPolicy.canSee(user, Visibility.PRIVATE, null, "bob")).isFalse();
    }

    @Test
    void anonymousIsPublicOnlyAndNullInputsFailClosed() {
        Principal anonymous = Principal.anonymous();
        assertThat(PermissionPolicy.can(anonymous, "tools.read", Visibility.PUBLIC, null, null)).isTrue();
        assertThat(PermissionPolicy.can(anonymous, "tools.read", Visibility.TEAM, "team-a", null)).isFalse();
        assertThat(PermissionPolicy.can(anonymous, "tools.read", Visibility.PRIVATE, null, null)).isFalse();
        assertThat(AccessPolicy.canSee(null, Visibility.PUBLIC, null, null)).isFalse();
        assertThat(AccessPolicy.canSee(anonymous, null, null, null)).isFalse();
    }
}
''')

mcp_test = root / 'core/src/test/java/icu/funkye/clever/mcp/Layer1PrivateVisibilityMcpE2ETest.java'
mcp_test.write_text(r'''package icu.funkye.clever.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.*;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskStore;
import java.net.InetSocketAddress;
import java.util.*;
import org.junit.jupiter.api.Test;

class Layer1PrivateVisibilityMcpE2ETest {
    private static final ObjectMapper JSON = new ObjectMapper();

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
        assertThat(names).containsExactlyInAnyOrder("public", "team", "own-private")
                .doesNotContain("other-private");

        ObjectNode params = JSON.createObjectNode();
        params.set("arguments", JSON.createObjectNode());
        assertThatThrownBy(() -> service.callTool("other-private", params, request))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unknown tool");
    }

    private static ToolRecord tool(String name, Visibility visibility, String teamId, String ownerId) {
        return new ToolRecord("id-" + name, "g1", name, null,
                JSON.createObjectNode().put("type", "object"), null, null, JSON.createObjectNode(), true,
                visibility, teamId, ownerId, 1, 1, 0);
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
        private final List<ToolRecord> tools;
        FixedRegistry(List<ToolRecord> tools) { this.tools = List.copyOf(tools); }
        @Override public List<GatewayRecord> listGateways(){ return List.of(new GatewayRecord("g1", "g", "http://example.test/mcp", "streamable-http", "open", null, true, Visibility.PUBLIC, null, "system", Map.of(), List.of(), 1, 1, 0, tools.size(), 0, 0)); }
        @Override public Optional<GatewayRecord> getGateway(String id){ return listGateways().stream().filter(g -> g.id().equals(id)).findFirst(); }
        @Override public GatewayRecord createGateway(GatewayRecord v){throw new UnsupportedOperationException();}
        @Override public GatewayRecord updateGateway(GatewayRecord v){throw new UnsupportedOperationException();}
        @Override public boolean deleteGateway(String id){return false;}
        @Override public void replaceSnapshot(String gatewayId,List<ToolRecord> tools,List<ResourceRecord> resources,List<PromptRecord> prompts){}
        @Override public List<ToolRecord> listTools(){return tools;}
        @Override public List<ToolRecord> listTools(boolean includeInactive){return tools;}
        @Override public Optional<ToolRecord> getTool(String id){return tools.stream().filter(t -> t.id().equals(id)).findFirst();}
        @Override public List<ResourceRecord> listResources(){return List.of();}
        @Override public List<ResourceRecord> listResources(boolean includeInactive){return List.of();}
        @Override public Optional<ResourceRecord> getResource(String id){return Optional.empty();}
        @Override public List<PromptRecord> listPrompts(){return List.of();}
        @Override public List<PromptRecord> listPrompts(boolean includeInactive){return List.of();}
        @Override public Optional<PromptRecord> getPrompt(String id){return Optional.empty();}
        @Override public List<ToolRecord> findToolsByName(String name){return tools.stream().filter(t -> t.name().equals(name)).toList();}
        @Override public List<ResourceRecord> findResourcesByUri(String uri){return List.of();}
        @Override public List<PromptRecord> findPromptsByName(String name){return List.of();}
    }
}
''')
print('hardened Layer-1 private visibility')
