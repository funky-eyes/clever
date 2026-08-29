from pathlib import Path


def replace_once(path, old, new):
    p = Path(path)
    text = p.read_text()
    count = text.count(old)
    if count != 1:
        raise SystemExit(f"expected one anchor in {path}, found {count}")
    p.write_text(text.replace(old, new, 1))


def write_new(path, content):
    p = Path(path)
    if p.exists():
        raise SystemExit(f"refusing to overwrite {path}")
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(content)


# ServerRecord: add a first-class gRPC service association while preserving every pre-0.3.33 constructor.
replace_once(
    "core/src/main/java/icu/funkye/clever/servers/ServerRecord.java",
    "        Set<String> a2aAgentIds,\n        long createdAt,\n",
    "        Set<String> a2aAgentIds,\n        Set<String> grpcServiceIds,\n        long createdAt,\n")
replace_once(
    "core/src/main/java/icu/funkye/clever/servers/ServerRecord.java",
    "        a2aAgentIds = Set.copyOf(a2aAgentIds == null ? Set.of() : a2aAgentIds);\n    }\n\n    /** Compatibility constructor for pre-A2A callers. */\n",
    "        a2aAgentIds = Set.copyOf(a2aAgentIds == null ? Set.of() : a2aAgentIds);\n        grpcServiceIds = Set.copyOf(grpcServiceIds == null ? Set.of() : grpcServiceIds);\n    }\n\n    /** Compatibility constructor for callers created before gRPC Server associations. */\n    public ServerRecord(\n            String id, String name, String description, String icon, List<String> tags, boolean enabled,\n            Visibility visibility, String teamId, String ownerId, Set<String> toolIds, Set<String> resourceIds,\n            Set<String> promptIds, Set<String> a2aAgentIds, long createdAt, long updatedAt, long version) {\n        this(id, name, description, icon, tags, enabled, visibility, teamId, ownerId, toolIds, resourceIds,\n                promptIds, a2aAgentIds, Set.of(), createdAt, updatedAt, version);\n    }\n\n    /** Compatibility constructor for pre-A2A callers. */\n")
replace_once(
    "core/src/main/java/icu/funkye/clever/servers/ServerRecord.java",
    "        this(id, name, description, icon, tags, enabled, visibility, teamId, ownerId, toolIds, resourceIds,\n                promptIds, Set.of(), createdAt, updatedAt, version);\n",
    "        this(id, name, description, icon, tags, enabled, visibility, teamId, ownerId, toolIds, resourceIds,\n                promptIds, Set.of(), Set.of(), createdAt, updatedAt, version);\n")

# JDBC uses the existing generic server association table; no schema/table migration is required.
replace_once(
    "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcServerStore.java",
    "            addAssociations(insert, server.id(), \"a2a\", server.a2aAgentIds());\n            insert.executeBatch();\n",
    "            addAssociations(insert, server.id(), \"a2a\", server.a2aAgentIds());\n            addAssociations(insert, server.id(), \"grpc\", server.grpcServiceIds());\n            insert.executeBatch();\n")
replace_once(
    "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcServerStore.java",
    "                associations(c, id, \"a2a\"),\n                rs.getLong(\"created_at\"), rs.getLong(\"updated_at\"), rs.getLong(\"version\"));\n",
    "                associations(c, id, \"a2a\"),\n                associations(c, id, \"grpc\"),\n                rs.getLong(\"created_at\"), rs.getLong(\"updated_at\"), rs.getLong(\"version\"));\n")

# ServerRegistryService validates the provider scope before accepting an association.
replace_once(
    "core/src/main/java/icu/funkye/clever/servers/ServerRegistryService.java",
    "import icu.funkye.clever.auth.Principal;\n",
    "import icu.funkye.clever.auth.Principal;\nimport icu.funkye.clever.grpc.GrpcServiceRecord;\nimport icu.funkye.clever.grpc.GrpcServiceStore;\n")
replace_once(
    "core/src/main/java/icu/funkye/clever/servers/ServerRegistryService.java",
    "    private final A2AAgentStore a2aAgents;\n",
    "    private final A2AAgentStore a2aAgents;\n    private final GrpcServiceStore grpcServices;\n")
old_ctors = '''    public ServerRegistryService(ServerStore servers, RegistryStore registry) {
        this(servers, registry, null, null);
    }

    public ServerRegistryService(ServerStore servers, RegistryStore registry, LocalCatalogStore localCatalog) {
        this(servers, registry, localCatalog, null);
    }

    public ServerRegistryService(ServerStore servers, RegistryStore registry, LocalCatalogStore localCatalog,
                                 A2AAgentStore a2aAgents) {
        this.servers = servers;
        this.registry = registry;
        this.localCatalog = localCatalog;
        this.a2aAgents = a2aAgents;
    }
'''
new_ctors = '''    public ServerRegistryService(ServerStore servers, RegistryStore registry) {
        this(servers, registry, null, null, null);
    }

    public ServerRegistryService(ServerStore servers, RegistryStore registry, LocalCatalogStore localCatalog) {
        this(servers, registry, localCatalog, null, null);
    }

    public ServerRegistryService(ServerStore servers, RegistryStore registry, LocalCatalogStore localCatalog,
                                 A2AAgentStore a2aAgents) {
        this(servers, registry, localCatalog, a2aAgents, null);
    }

    public ServerRegistryService(ServerStore servers, RegistryStore registry, LocalCatalogStore localCatalog,
                                 A2AAgentStore a2aAgents, GrpcServiceStore grpcServices) {
        this.servers = servers;
        this.registry = registry;
        this.localCatalog = localCatalog;
        this.a2aAgents = a2aAgents;
        this.grpcServices = grpcServices;
    }
'''
replace_once("core/src/main/java/icu/funkye/clever/servers/ServerRegistryService.java", old_ctors, new_ctors)
replace_once(
    "core/src/main/java/icu/funkye/clever/servers/ServerRegistryService.java",
    '''        for (String id : server.a2aAgentIds()) {
            ScopedEntity child = a2aScope(id).orElseThrow(() -> new IllegalArgumentException("Unknown A2A agent id: " + id));
            validateChild(server, caller, "a2a.read", child, "A2A agent", id);
        }
''',
    '''        for (String id : server.a2aAgentIds()) {
            ScopedEntity child = a2aScope(id).orElseThrow(() -> new IllegalArgumentException("Unknown A2A agent id: " + id));
            validateChild(server, caller, "a2a.read", child, "A2A agent", id);
        }
        for (String id : server.grpcServiceIds()) {
            ScopedEntity child = grpcScope(id).orElseThrow(() -> new IllegalArgumentException("Unknown gRPC service id: " + id));
            validateChild(server, caller, "grpc.read", child, "gRPC service", id);
        }
''')
replace_once(
    "core/src/main/java/icu/funkye/clever/servers/ServerRegistryService.java",
    '''    public Set<String> visibleA2AAgentIds(ServerRecord server, Principal caller) throws Exception {
        return visibleIds(server.a2aAgentIds(), caller, "a2a.read", EntityKind.A2A);
    }

''',
    '''    public Set<String> visibleA2AAgentIds(ServerRecord server, Principal caller) throws Exception {
        return visibleIds(server.a2aAgentIds(), caller, "a2a.read", EntityKind.A2A);
    }

    public Set<String> visibleGrpcServiceIds(ServerRecord server, Principal caller) throws Exception {
        return visibleIds(server.grpcServiceIds(), caller, "grpc.read", EntityKind.GRPC);
    }

''')
replace_once(
    "core/src/main/java/icu/funkye/clever/servers/ServerRegistryService.java",
    '''                case PROMPT -> promptScope(id);
                case A2A -> a2aScope(id);
            };
''',
    '''                case PROMPT -> promptScope(id);
                case A2A -> a2aScope(id);
                case GRPC -> grpcScope(id);
            };
''')
replace_once(
    "core/src/main/java/icu/funkye/clever/servers/ServerRegistryService.java",
    '''    private Optional<ScopedEntity> a2aScope(String id) throws Exception {
        if (a2aAgents == null) return Optional.empty();
        Optional<A2AAgentRecord> agent = a2aAgents.get(id);
        return agent.map(value -> new ScopedEntity(value.visibility(), value.teamId(), value.ownerId()));
    }

''',
    '''    private Optional<ScopedEntity> a2aScope(String id) throws Exception {
        if (a2aAgents == null) return Optional.empty();
        Optional<A2AAgentRecord> agent = a2aAgents.get(id);
        return agent.map(value -> new ScopedEntity(value.visibility(), value.teamId(), value.ownerId()));
    }

    private Optional<ScopedEntity> grpcScope(String id) throws Exception {
        if (grpcServices == null) return Optional.empty();
        Optional<GrpcServiceRecord> service = grpcServices.get(id);
        return service.map(value -> new ScopedEntity(value.visibility(), value.teamId(), value.ownerId()));
    }

''')
replace_once(
    "core/src/main/java/icu/funkye/clever/servers/ServerRegistryService.java",
    "    private enum EntityKind { TOOL, RESOURCE, PROMPT, A2A }\n",
    "    private enum EntityKind { TOOL, RESOURCE, PROMPT, A2A, GRPC }\n")

# Management API round-trips gRPC service associations and treats them as Tool catalog changes.
replace_once(
    "core/src/main/java/icu/funkye/clever/servers/ServerManagementApi.java",
    '''                idSet(body.get("associated_a2a_agents"), "associated_a2a_agents"),
                now,
''',
    '''                idSet(body.get("associated_a2a_agents"), "associated_a2a_agents"),
                idSet(body.get("associated_grpc_services"), "associated_grpc_services"),
                now,
''')
replace_once(
    "core/src/main/java/icu/funkye/clever/servers/ServerManagementApi.java",
    '''                body.has("associated_a2a_agents")
                        ? idSet(body.get("associated_a2a_agents"), "associated_a2a_agents") : existing.a2aAgentIds(),
                existing.createdAt(),
''',
    '''                body.has("associated_a2a_agents")
                        ? idSet(body.get("associated_a2a_agents"), "associated_a2a_agents") : existing.a2aAgentIds(),
                body.has("associated_grpc_services")
                        ? idSet(body.get("associated_grpc_services"), "associated_grpc_services") : existing.grpcServiceIds(),
                existing.createdAt(),
''')
replace_once(
    "core/src/main/java/icu/funkye/clever/servers/ServerManagementApi.java",
    '''            if (scopeChanged || !existing.toolIds().equals(updated.toolIds())) changes.serverToolsChanged(updated);
''',
    '''            if (scopeChanged || !existing.toolIds().equals(updated.toolIds())
                    || !existing.grpcServiceIds().equals(updated.grpcServiceIds())) changes.serverToolsChanged(updated);
''')
replace_once(
    "core/src/main/java/icu/funkye/clever/servers/ServerManagementApi.java",
    '''        Set<String> visibleA2A = registry.visibleA2AAgentIds(server, principal);
        appendIds(node, "associated_tools", visibleTools);
''',
    '''        Set<String> visibleA2A = registry.visibleA2AAgentIds(server, principal);
        Set<String> visibleGrpc = registry.visibleGrpcServiceIds(server, principal);
        appendIds(node, "associated_tools", visibleTools);
''')
replace_once(
    "core/src/main/java/icu/funkye/clever/servers/ServerManagementApi.java",
    '''        appendIds(node, "associated_a2a_agents", visibleA2A);
        node.put("created_at", server.createdAt());
''',
    '''        appendIds(node, "associated_a2a_agents", visibleA2A);
        appendIds(node, "associated_grpc_services", visibleGrpc);
        node.put("created_at", server.createdAt());
''')

# Unified MCP service applies the same Server association boundary to gRPC-backed Tools.
replace_once(
    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java",
    '''        if (serverScope == null || !serverScope.toolIds().isEmpty() || !serverScope.a2aAgentIds().isEmpty()) {
''',
    '''        if (serverScope == null || !serverScope.toolIds().isEmpty() || !serverScope.a2aAgentIds().isEmpty()
                || !serverScope.grpcServiceIds().isEmpty()) {
''')
replace_once(
    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java",
    '''        if (grpcTools != null && serverScope == null && request.principal().hasPermission("grpc.read")) {
            for (GrpcMcpToolProvider.Binding binding : grpcTools.list(request.principal())) {
                ObjectNode node = grpcTools.toolJson(binding);
                if (McpHeaderCodec.validToolDefinition(node)) result.add(node);
            }
        }
''',
    '''        if (grpcTools != null && request.principal().hasPermission("grpc.read")) {
            for (GrpcMcpToolProvider.Binding binding : grpcTools.list(request.principal())) {
                if (!inServer(binding.service().id(), EntityKind.GRPC)) continue;
                ObjectNode node = grpcTools.toolJson(binding);
                if (McpHeaderCodec.validToolDefinition(node)) result.add(node);
            }
        }
''')
replace_once(
    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java",
    '''        Optional<GrpcMcpToolProvider.Binding> grpc = grpcTools == null || serverScope != null
                ? Optional.empty() : grpcTools.findForInvoke(name, request.principal());
''',
    '''        Optional<GrpcMcpToolProvider.Binding> grpc = grpcTools == null
                ? Optional.empty() : grpcTools.findForInvoke(name, request.principal())
                        .filter(value -> inServer(value.service().id(), EntityKind.GRPC));
''')
replace_once(
    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java",
    '''            case PROMPT -> serverScope.promptIds().contains(id);
            case A2A -> serverScope.a2aAgentIds().contains(id);
        };
''',
    '''            case PROMPT -> serverScope.promptIds().contains(id);
            case A2A -> serverScope.a2aAgentIds().contains(id);
            case GRPC -> serverScope.grpcServiceIds().contains(id);
        };
''')
replace_once(
    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java",
    "    private enum EntityKind { TOOL, RESOURCE, PROMPT, A2A }\n",
    "    private enum EntityKind { TOOL, RESOURCE, PROMPT, A2A, GRPC }\n")

# Virtual Server handler passes the shared provider while retaining all old constructors.
replace_once(
    "core/src/main/java/icu/funkye/clever/servers/VirtualServerMcpHandler.java",
    "import icu.funkye.clever.auth.Principal;\n",
    "import icu.funkye.clever.auth.Principal;\nimport icu.funkye.clever.grpc.GrpcMcpToolProvider;\n")
replace_once(
    "core/src/main/java/icu/funkye/clever/servers/VirtualServerMcpHandler.java",
    "    private final PlatformRuntimeMetrics metrics;\n",
    "    private final PlatformRuntimeMetrics metrics;\n    private final GrpcMcpToolProvider grpcTools;\n")
old_long = '''    public VirtualServerMcpHandler(ServerStore servers, RegistryStore registry, McpUpstreamClient upstream,
                                   TaskStore tasks, AuthService auth, boolean authRequired,
                                   SubscriptionService subscriptions, LocalCatalogStore localCatalog,
                                   LocalToolExecutor localToolExecutor, A2AAgentStore a2aAgents, A2AExecutor a2aExecutor,
                                   PlatformRuntimeMetrics metrics) {
        this.servers = servers;
        this.registry = registry;
        this.upstream = upstream;
        this.tasks = tasks;
        this.auth = auth;
        this.authRequired = authRequired;
        this.subscriptions = subscriptions;
        this.localCatalog = localCatalog;
        this.localToolExecutor = localToolExecutor;
        this.a2aAgents = a2aAgents;
        this.a2aExecutor = a2aExecutor;
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
    }
'''
new_long = '''    public VirtualServerMcpHandler(ServerStore servers, RegistryStore registry, McpUpstreamClient upstream,
                                   TaskStore tasks, AuthService auth, boolean authRequired,
                                   SubscriptionService subscriptions, LocalCatalogStore localCatalog,
                                   LocalToolExecutor localToolExecutor, A2AAgentStore a2aAgents, A2AExecutor a2aExecutor,
                                   PlatformRuntimeMetrics metrics) {
        this(servers, registry, upstream, tasks, auth, authRequired, subscriptions, localCatalog, localToolExecutor,
                a2aAgents, a2aExecutor, metrics, null);
    }

    public VirtualServerMcpHandler(ServerStore servers, RegistryStore registry, McpUpstreamClient upstream,
                                   TaskStore tasks, AuthService auth, boolean authRequired,
                                   SubscriptionService subscriptions, LocalCatalogStore localCatalog,
                                   LocalToolExecutor localToolExecutor, A2AAgentStore a2aAgents, A2AExecutor a2aExecutor,
                                   PlatformRuntimeMetrics metrics, GrpcMcpToolProvider grpcTools) {
        this.servers = servers;
        this.registry = registry;
        this.upstream = upstream;
        this.tasks = tasks;
        this.auth = auth;
        this.authRequired = authRequired;
        this.subscriptions = subscriptions;
        this.localCatalog = localCatalog;
        this.localToolExecutor = localToolExecutor;
        this.a2aAgents = a2aAgents;
        this.a2aExecutor = a2aExecutor;
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
        this.grpcTools = grpcTools;
    }
'''
replace_once("core/src/main/java/icu/funkye/clever/servers/VirtualServerMcpHandler.java", old_long, new_long)
replace_once(
    "core/src/main/java/icu/funkye/clever/servers/VirtualServerMcpHandler.java",
    '''                new RegistryMcpGatewayService(registry, upstream, tasks, servers, server, localCatalog, localToolExecutor,
                        a2aAgents, a2aExecutor, metrics),
''',
    '''                new RegistryMcpGatewayService(registry, upstream, tasks, servers, server, localCatalog, localToolExecutor,
                        a2aAgents, a2aExecutor, metrics, grpcTools),
''')

# Application wiring reuses the same JDBC-backed store/provider for management and data plane.
replace_once(
    "core/src/main/java/icu/funkye/clever/CleverApplication.java",
    "        ServerRegistryService serverRegistry = new ServerRegistryService(serverStore, store, localCatalog, a2aAgents);\n",
    "        ServerRegistryService serverRegistry = new ServerRegistryService(serverStore, store, localCatalog, a2aAgents, grpcServices);\n")
replace_once(
    "core/src/main/java/icu/funkye/clever/CleverApplication.java",
    '''        router.post("/servers/{id}/mcp", new VirtualServerMcpHandler(
                serverStore, store, upstream, taskStore, auth, config.authRequired(), subscriptions, localCatalog,
                localToolExecutor, a2aAgents, a2aExecutor, platformMetrics));
''',
    '''        router.post("/servers/{id}/mcp", new VirtualServerMcpHandler(
                serverStore, store, upstream, taskStore, auth, config.authRequired(), subscriptions, localCatalog,
                localToolExecutor, a2aAgents, a2aExecutor, platformMetrics, grpcTools));
''')

# Extend the existing gRPC/MCP integration test with the Virtual Server boundary.
replace_once(
    "core/src/test/java/icu/funkye/clever/mcp/RegistryMcpGrpcIntegrationTest.java",
    "import icu.funkye.clever.routing.GatewayRequest;\n",
    "import icu.funkye.clever.routing.GatewayRequest;\nimport icu.funkye.clever.servers.ServerRecord;\n")
replace_once(
    "core/src/test/java/icu/funkye/clever/mcp/RegistryMcpGrpcIntegrationTest.java",
    "import java.util.Optional;\n",
    "import java.util.Optional;\nimport java.util.Set;\n")
insert_test_anchor = '''    private static RegistryMcpGatewayService service(GrpcMcpToolProvider grpc) {
        return new RegistryMcpGatewayService(emptyRegistry(), null, disabledTasks(), null, null,
                null, null, null, null, PlatformRuntimeMetrics.disabled(), grpc);
    }
'''
insert_test = '''    @Test
    void virtualServerOnlyExposesAssociatedGrpcServices() throws Exception {
        Fixture fixture = fixture((service, snapshot, method, arguments) -> JSON.createObjectNode().put("status", "SERVING"));
        String name = service(fixture.provider()).listTools(request()).get(0).path("name").asText();
        ServerRecord associated = new ServerRecord("server-1", "server", null, null, List.of(), true,
                Visibility.PRIVATE, null, "bootstrap", Set.of(), Set.of(), Set.of(), Set.of(), Set.of("g1"), 1, 2, 0);
        ServerRecord empty = new ServerRecord("server-2", "server-empty", null, null, List.of(), true,
                Visibility.PRIVATE, null, "bootstrap", Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), 1, 2, 0);

        RegistryMcpGatewayService scoped = service(fixture.provider(), associated);
        assertThat(scoped.listTools(request())).hasSize(1);
        ObjectNode params = JSON.createObjectNode();
        params.put("name", name);
        params.set("arguments", JSON.createObjectNode());
        assertThat(scoped.callTool(name, params, request()).path("isError").asBoolean()).isFalse();
        assertThat(service(fixture.provider(), empty).listTools(request())).isEmpty();
    }

    private static RegistryMcpGatewayService service(GrpcMcpToolProvider grpc) {
        return service(grpc, null);
    }

    private static RegistryMcpGatewayService service(GrpcMcpToolProvider grpc, ServerRecord server) {
        return new RegistryMcpGatewayService(emptyRegistry(), null, disabledTasks(), null, server,
                null, null, null, null, PlatformRuntimeMetrics.disabled(), grpc);
    }
'''
replace_once("core/src/test/java/icu/funkye/clever/mcp/RegistryMcpGrpcIntegrationTest.java", insert_test_anchor, insert_test)

write_new("core/src/test/java/icu/funkye/clever/persistence/JdbcServerStoreGrpcAssociationTest.java", '''package icu.funkye.clever.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import icu.funkye.clever.persistence.jdbc.JdbcServerStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.servers.ServerRecord;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Set;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

class JdbcServerStoreGrpcAssociationTest {
    @Test
    void roundTripsGrpcAssociationsThroughGenericServerEntityTable() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:server-grpc;DB_CLOSE_DELAY=-1");
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("""
                    CREATE TABLE clever_server(
                      id VARCHAR(64) PRIMARY KEY,name VARCHAR(255) NOT NULL,description VARCHAR(1024),icon VARCHAR(1024),
                      tags_json CLOB NOT NULL,enabled BOOLEAN NOT NULL,visibility VARCHAR(32) NOT NULL,
                      team_id VARCHAR(64),owner_id VARCHAR(64),created_at BIGINT NOT NULL,updated_at BIGINT NOT NULL,
                      version BIGINT NOT NULL)
                    """);
            s.execute("""
                    CREATE TABLE clever_server_entity(
                      server_id VARCHAR(64) NOT NULL,entity_type VARCHAR(32) NOT NULL,entity_id VARCHAR(128) NOT NULL,
                      PRIMARY KEY(server_id,entity_type,entity_id))
                    """);
        }
        JdbcServerStore store = new JdbcServerStore(dataSource);
        ServerRecord initial = new ServerRecord("s1", "server", null, null, List.of(), true, Visibility.PRIVATE,
                null, "owner", Set.of(), Set.of(), Set.of(), Set.of(), Set.of("grpc-a", "grpc-b"), 1, 1, 0);
        ServerRecord created = store.create(initial);
        assertThat(created.grpcServiceIds()).containsExactlyInAnyOrder("grpc-a", "grpc-b");

        ServerRecord updated = new ServerRecord(created.id(), created.name(), null, null, List.of(), true,
                Visibility.PRIVATE, null, "owner", Set.of(), Set.of(), Set.of(), Set.of(), Set.of("grpc-c"),
                created.createdAt(), 2, created.version());
        ServerRecord saved = store.update(updated);
        assertThat(saved.grpcServiceIds()).containsExactly("grpc-c");
        assertThat(store.get("s1").orElseThrow().grpcServiceIds()).containsExactly("grpc-c");
    }
}
''')
