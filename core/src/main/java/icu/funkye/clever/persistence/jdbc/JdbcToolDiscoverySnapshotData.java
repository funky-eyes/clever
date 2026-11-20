package icu.funkye.clever.persistence.jdbc;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.grpc.GrpcDiscoverySnapshot;
import icu.funkye.clever.grpc.GrpcMcpToolProvider;
import icu.funkye.clever.grpc.GrpcMethodDefinition;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.localcatalog.LocalToolRecord;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.servers.ServerRecord;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Discovery projections read on the caller's transaction; never starts an independent snapshot. */
public final class JdbcToolDiscoverySnapshotData {
    /** Enabled stores must all be readable in the same authoritative transaction. */
    public record Capabilities(boolean localTools, boolean a2a, boolean grpc) {
        public static Capabilities allEnabled() {
            return new Capabilities(true, true, true);
        }
    }

    private final Capabilities capabilities;
    private final List<LocalToolRecord> localTools;
    private final List<A2AAgentRecord> agents;
    private final List<GrpcServiceRecord> services;
    private final Map<String, GrpcDiscoverySnapshot> discoveries;
    private final Map<String, ServerRecord> servers;
    private final Map<String, List<LocalToolRecord>> localToolsByName;
    private final Map<String, LocalToolRecord> localToolsById;
    private final Map<String, List<A2AAgentRecord>> agentsByName;
    private final Map<String, A2AAgentRecord> agentsById;
    private final Map<String, List<GrpcEntry>> grpcByName;

    private record GrpcEntry(GrpcServiceRecord service, GrpcDiscoverySnapshot discovery, GrpcMethodDefinition method) {}

    private JdbcToolDiscoverySnapshotData(
            Capabilities capabilities,
            List<LocalToolRecord> localTools,
            List<A2AAgentRecord> agents,
            List<GrpcServiceRecord> services,
            Map<String, GrpcDiscoverySnapshot> discoveries,
            Map<String, ServerRecord> servers) {
        this.capabilities = capabilities;
        this.localTools = List.copyOf(localTools);
        this.agents = List.copyOf(agents);
        this.services = List.copyOf(services);
        this.discoveries = Map.copyOf(discoveries);
        this.servers = Map.copyOf(servers);
        var localNames = new LinkedHashMap<String, List<LocalToolRecord>>();
        var localIds = new LinkedHashMap<String, LocalToolRecord>();
        for (var tool : this.localTools) {
            localNames
                    .computeIfAbsent(tool.name(), ignored -> new ArrayList<>())
                    .add(tool);
            localIds.put(tool.id(), tool);
        }
        this.localToolsByName = freezeLists(localNames);
        this.localToolsById = Map.copyOf(localIds);
        var agentNames = new LinkedHashMap<String, List<A2AAgentRecord>>();
        var agentIds = new LinkedHashMap<String, A2AAgentRecord>();
        for (var agent : this.agents) {
            agentNames
                    .computeIfAbsent(agent.name(), ignored -> new ArrayList<>())
                    .add(agent);
            agentIds.put(agent.id(), agent);
        }
        this.agentsByName = freezeLists(agentNames);
        this.agentsById = Map.copyOf(agentIds);
        var grpcNames = new LinkedHashMap<String, List<GrpcEntry>>();
        for (var service : this.services) {
            var state = this.discoveries.get(service.id());
            if (state == null || !state.reachable() || state.configVersion() != service.version()) continue;
            for (var method : state.methods()) {
                if (method.clientStreaming() || method.serverStreaming()) continue;
                grpcNames
                        .computeIfAbsent(GrpcMcpToolProvider.toolName(service, method), ignored -> new ArrayList<>())
                        .add(new GrpcEntry(service, state, method));
            }
        }
        this.grpcByName = freezeLists(grpcNames);
    }

    private static <T> Map<String, List<T>> freezeLists(Map<String, List<T>> input) {
        input.replaceAll((key, values) -> List.copyOf(values));
        return Map.copyOf(input);
    }

    static JdbcToolDiscoverySnapshotData load(
            Connection connection, DataSource dataSource, SecretCipher cipher, Capabilities capabilities)
            throws Exception {
        // Each enabled store is mandatory; an explicitly disabled module is never queried.
        List<LocalToolRecord> local = new ArrayList<>();
        if (capabilities.localTools()) {
            var store = new JdbcLocalCatalogStore(dataSource, cipher);
            try (var st = connection.prepareStatement(
                            "SELECT * FROM clever_local_tool WHERE enabled=TRUE ORDER BY name,id");
                    var rows = st.executeQuery()) {
                while (rows.next()) {
                    local.add(store.readTool(rows));
                }
            }
        }
        List<A2AAgentRecord> agents = new ArrayList<>();
        if (capabilities.a2a()) {
            var store = new JdbcA2AAgentStore(dataSource, cipher);
            try (var st = connection.prepareStatement(
                            "SELECT * FROM clever_a2a_agent WHERE enabled=TRUE ORDER BY name,id");
                    var rows = st.executeQuery()) {
                while (rows.next()) agents.add(store.read(rows));
            }
        }
        List<GrpcServiceRecord> services = new ArrayList<>();
        Map<String, GrpcDiscoverySnapshot> discoveries = new LinkedHashMap<>();
        if (capabilities.grpc()) {
            var store = new JdbcGrpcServiceStore(dataSource, cipher);
            try (var st = connection.prepareStatement(
                            "SELECT * FROM clever_grpc_service WHERE enabled=TRUE ORDER BY name,id");
                    var rows = st.executeQuery()) {
                while (rows.next()) services.add(store.read(rows));
            }
            try (var st = connection.prepareStatement(
                            "SELECT d.* FROM clever_grpc_discovery d JOIN clever_grpc_service s ON s.id=d.service_id WHERE s.enabled=TRUE");
                    var rows = st.executeQuery()) {
                while (rows.next()) {
                    var value = JdbcGrpcServiceStore.readDiscovery(rows);
                    discoveries.put(value.serviceId(), value);
                }
            }
        }
        Map<String, Map<String, Set<String>>> associations = new LinkedHashMap<>();
        try (var st = connection.prepareStatement("SELECT server_id,entity_type,entity_id FROM clever_server_entity");
                var rows = st.executeQuery()) {
            while (rows.next())
                associations
                        .computeIfAbsent(rows.getString(1), ignored -> new LinkedHashMap<>())
                        .computeIfAbsent(rows.getString(2), ignored -> new LinkedHashSet<>())
                        .add(rows.getString(3));
        }
        Map<String, ServerRecord> servers = new LinkedHashMap<>();
        try (var st = connection.prepareStatement(
                        "SELECT s.*, i.incarnation FROM clever_server s LEFT JOIN clever_server_incarnation i ON i.server_id=s.id ORDER BY s.name,s.id");
                var rows = st.executeQuery()) {
            while (rows.next()) {
                ServerRecord server =
                        JdbcServerStore.readSnapshot(rows, associations.getOrDefault(rows.getString("id"), Map.of()));
                servers.put(server.id(), server);
            }
        }
        return new JdbcToolDiscoverySnapshotData(capabilities, local, agents, services, discoveries, servers);
    }

    private static JsonNode copy(JsonNode value) {
        return value == null ? null : value.deepCopy();
    }

    /** Keep cached execution configuration private: every mutable JSON value is copied on read. */
    private static LocalToolRecord copy(LocalToolRecord tool) {
        return new LocalToolRecord(
                tool.id(),
                tool.name(),
                tool.displayName(),
                tool.url(),
                tool.requestType(),
                tool.description(),
                copy(tool.headers()),
                copy(tool.inputSchema()),
                copy(tool.outputSchema()),
                copy(tool.annotations()),
                copy(tool.extensionMetadata()),
                tool.jsonPathFilter(),
                copy(tool.tags()),
                tool.authType(),
                copy(tool.authConfig()),
                tool.rateLimit(),
                tool.timeoutMs(),
                tool.baseUrl(),
                tool.pathTemplate(),
                copy(tool.queryMapping()),
                copy(tool.headerMapping()),
                copy(tool.cookieMapping()),
                tool.bodyMode(),
                tool.bodyArgument(),
                tool.bodyContentType(),
                tool.exposePassthrough(),
                copy(tool.allowlist()),
                copy(tool.pluginChainPre()),
                copy(tool.pluginChainPost()),
                tool.enabled(),
                tool.visibility(),
                tool.teamId(),
                tool.ownerId(),
                tool.createdAt(),
                tool.updatedAt(),
                tool.version());
    }

    public Capabilities capabilities() {
        return capabilities;
    }

    private static void require(boolean available, String module) {
        if (!available) throw new IllegalStateException(module + " discovery module is disabled");
    }

    public List<LocalToolRecord> localTools() {
        require(capabilities.localTools(), "local Tool");
        return localTools.stream().map(JdbcToolDiscoverySnapshotData::copy).toList();
    }

    /** Case-sensitive lookup with only matching records defensively copied. */
    public List<LocalToolRecord> localToolsNamed(String name) {
        require(capabilities.localTools(), "local Tool");
        return name == null
                ? List.of()
                : localToolsByName.getOrDefault(name, List.of()).stream()
                        .map(JdbcToolDiscoverySnapshotData::copy)
                        .toList();
    }

    public Optional<LocalToolRecord> localToolById(String id) {
        require(capabilities.localTools(), "local Tool");
        return id == null
                ? Optional.empty()
                : Optional.ofNullable(localToolsById.get(id)).map(JdbcToolDiscoverySnapshotData::copy);
    }

    public List<A2AAgentRecord> agents() {
        require(capabilities.a2a(), "A2A");
        return agents.stream().map(JdbcToolDiscoverySnapshotData::copyAgent).toList();
    }

    private static A2AAgentRecord copyAgent(A2AAgentRecord a) {
        return new A2AAgentRecord(
                a.id(),
                a.name(),
                a.endpointUrl(),
                a.agentType(),
                a.protocolVersion(),
                a.description(),
                a.passthroughHeaders(),
                a.authType(),
                copy(a.authConfig()),
                a.tags(),
                a.timeoutMs(),
                a.enabled(),
                a.visibility(),
                a.teamId(),
                a.ownerId(),
                a.createdAt(),
                a.updatedAt(),
                a.version());
    }

    public List<A2AAgentRecord> agentsNamed(String name) {
        require(capabilities.a2a(), "A2A");
        return name == null
                ? List.of()
                : agentsByName.getOrDefault(name, List.of()).stream()
                        .map(JdbcToolDiscoverySnapshotData::copyAgent)
                        .toList();
    }

    public Optional<A2AAgentRecord> agentById(String id) {
        require(capabilities.a2a(), "A2A");
        return id == null
                ? Optional.empty()
                : Optional.ofNullable(agentsById.get(id)).map(JdbcToolDiscoverySnapshotData::copyAgent);
    }

    public List<GrpcServiceRecord> services() {
        require(capabilities.grpc(), "gRPC");
        return services.stream().map(JdbcToolDiscoverySnapshotData::copyService).toList();
    }

    private static GrpcServiceRecord copyService(GrpcServiceRecord s) {
        return new GrpcServiceRecord(
                s.id(),
                s.name(),
                s.target(),
                s.description(),
                s.reflectionEnabled(),
                s.tlsEnabled(),
                s.tlsCertPath(),
                s.tlsKeyPath(),
                copy(s.grpcMetadata()),
                s.tags(),
                s.timeoutMs(),
                s.maxMessageBytes(),
                s.enabled(),
                s.visibility(),
                s.teamId(),
                s.ownerId(),
                s.createdAt(),
                s.updatedAt(),
                s.version());
    }

    private static GrpcMethodDefinition copyMethod(GrpcMethodDefinition m) {
        return new GrpcMethodDefinition(
                m.serviceName(),
                m.methodName(),
                m.fullName(),
                m.inputType(),
                m.outputType(),
                m.clientStreaming(),
                m.serverStreaming(),
                m.inputSchema(),
                m.outputSchema());
    }

    private static GrpcDiscoverySnapshot copyDiscovery(GrpcDiscoverySnapshot d) {
        return new GrpcDiscoverySnapshot(
                d.serviceId(),
                d.configVersion(),
                d.reachable(),
                d.serviceCount(),
                d.methods().stream()
                        .map(JdbcToolDiscoverySnapshotData::copyMethod)
                        .toList(),
                d.descriptorSetBase64(),
                d.lastReflection());
    }

    /** Returns all matching unary bindings; callers still enforce principal and Server scope. */
    public List<GrpcMcpToolProvider.Binding> grpcBindingsNamed(String name) {
        require(capabilities.grpc(), "gRPC");
        return name == null
                ? List.of()
                : grpcByName.getOrDefault(name, List.of()).stream()
                        .map(e -> new GrpcMcpToolProvider.Binding(
                                copyService(e.service()), copyDiscovery(e.discovery()), copyMethod(e.method()), name))
                        .toList();
    }

    public Map<String, GrpcDiscoverySnapshot> discoveries() {
        require(capabilities.grpc(), "gRPC");
        Map<String, GrpcDiscoverySnapshot> result = new LinkedHashMap<>();
        discoveries.forEach((key, d) -> result.put(key, copyDiscovery(d)));
        return Map.copyOf(result);
    }

    public Map<String, ServerRecord> servers() {
        return servers;
    }
}
