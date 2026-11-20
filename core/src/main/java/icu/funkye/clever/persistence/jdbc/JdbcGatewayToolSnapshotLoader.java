package icu.funkye.clever.persistence.jdbc;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.security.SecretCipher;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Loads Gateway and Tool metadata from a single consistent database snapshot.
 *
 * <p>The caller must supply the authoritative primary datasource. This component is not wired into
 * request handling: authentication, authorization, other catalog kinds and dispatch-time fences
 * require compatible freshness guarantees before it can be used there.
 */
public final class JdbcGatewayToolSnapshotLoader {
    private final DataSource dataSource;
    private final SecretCipher cipher;
    private final JdbcToolDiscoverySnapshotData.Capabilities capabilities;

    public JdbcGatewayToolSnapshotLoader(DataSource dataSource, SecretCipher cipher) {
        this(dataSource, cipher, JdbcToolDiscoverySnapshotData.Capabilities.allEnabled());
    }

    public JdbcGatewayToolSnapshotLoader(
            DataSource dataSource, SecretCipher cipher, JdbcToolDiscoverySnapshotData.Capabilities capabilities) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.cipher = Objects.requireNonNull(cipher);
        this.capabilities = Objects.requireNonNull(capabilities);
    }

    /** Can be supplied as {@code loader::load} to a bounded background snapshot refresher. */
    public Snapshot load() throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            connection.setReadOnly(true);
            // H2 repeatable read may expose changes to tables first touched later in the
            // transaction. Match the composite loader's stronger H2 snapshot semantics.
            int isolation = "H2".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName())
                    ? Connection.TRANSACTION_SERIALIZABLE
                    : Connection.TRANSACTION_REPEATABLE_READ;
            connection.setTransactionIsolation(isolation);
            if (connection.getTransactionIsolation() != isolation)
                throw new IllegalStateException("Consistent snapshot isolation required");
            connection.setAutoCommit(false);
            try {
                Snapshot result = load(connection);
                connection.commit();
                return result;
            } catch (Exception | Error failure) {
                try {
                    connection.rollback();
                } catch (Exception rollback) {
                    failure.addSuppressed(rollback);
                }
                throw failure;
            }
        }
    }

    /** Reads on the caller-owned repeatable-read transaction without committing or closing it. */
    Snapshot load(Connection connection) throws Exception {
        List<GatewayRecord> gateways = new ArrayList<>();
        try (var statement = connection.prepareStatement(
                        """
            SELECT g.*,
              (SELECT COUNT(*) FROM clever_tool t WHERE t.gateway_id=g.id AND t.enabled=TRUE) AS tool_count,
              (SELECT COUNT(*) FROM clever_prompt p WHERE p.gateway_id=g.id AND p.enabled=TRUE) AS prompt_count,
              (SELECT COUNT(*) FROM clever_resource r WHERE r.gateway_id=g.id AND r.enabled=TRUE) AS resource_count
            FROM clever_gateway g ORDER BY g.name, g.id
            """);
                var rows = statement.executeQuery()) {
            while (rows.next()) gateways.add(JdbcRegistryRowMapper.readGateway(rows, cipher));
        }
        List<ToolRecord> tools = new ArrayList<>();
        try (var statement = connection.prepareStatement("SELECT t.* FROM clever_tool t ORDER BY t.name,t.id");
                var rows = statement.executeQuery()) {
            while (rows.next()) tools.add(JdbcRegistryRowMapper.readTool(rows));
        }
        List<String> toolIdOrder = new ArrayList<>();
        try (var statement = connection.prepareStatement("SELECT id FROM clever_tool ORDER BY id");
                var rows = statement.executeQuery()) {
            while (rows.next()) toolIdOrder.add(rows.getString(1));
        }
        JdbcToolDiscoverySnapshotData discovery =
                JdbcToolDiscoverySnapshotData.load(connection, dataSource, cipher, capabilities);
        return new Snapshot(gateways, tools, toolIdOrder, discovery);
    }

    /** Immutable indexed view; returned records are copied because Jackson nodes are mutable. */
    public static final class Snapshot {
        private final Map<String, GatewayRecord> gateways;
        private final Map<String, ToolRecord> tools;
        private final List<String> gatewayOrder;
        private final List<String> toolOrder;
        private final Map<String, List<String>> toolsByName;
        private final JdbcToolDiscoverySnapshotData discovery;

        private Snapshot(
                List<GatewayRecord> gatewayRecords,
                List<ToolRecord> toolRecords,
                List<String> toolIdOrder,
                JdbcToolDiscoverySnapshotData discovery) {
            this.discovery = Objects.requireNonNull(discovery);
            Map<String, GatewayRecord> gs = new LinkedHashMap<>();
            for (GatewayRecord value : gatewayRecords) gs.put(value.id(), copy(value));
            Map<String, ToolRecord> ts = new LinkedHashMap<>();
            for (ToolRecord value : toolRecords) ts.put(value.id(), copy(value));
            gateways = Map.copyOf(gs);
            tools = Map.copyOf(ts);
            gatewayOrder = List.copyOf(gs.keySet());
            toolOrder = List.copyOf(ts.keySet());
            Map<String, List<String>> names = new LinkedHashMap<>();
            for (String id : toolIdOrder) {
                ToolRecord tool = ts.get(id);
                if (tool != null)
                    names.computeIfAbsent(tool.name(), ignored -> new ArrayList<>())
                            .add(id);
            }
            names.replaceAll((name, ids) -> List.copyOf(ids));
            toolsByName = Map.copyOf(names);
        }

        public JdbcToolDiscoverySnapshotData discovery() {
            return discovery;
        }

        public List<GatewayRecord> listGateways() {
            return gatewayOrder.stream().map(gateways::get).map(Snapshot::copy).toList();
        }

        public Optional<GatewayRecord> getGateway(String id) {
            return Optional.ofNullable(gateways.get(id)).map(Snapshot::copy);
        }

        public Optional<ToolRecord> getTool(String id) {
            return Optional.ofNullable(tools.get(id)).map(Snapshot::copy);
        }

        public List<ToolRecord> listTools(boolean includeInactive) {
            return toolOrder.stream()
                    .map(tools::get)
                    .filter(tool -> {
                        GatewayRecord gateway = gateways.get(tool.gatewayId());
                        return gateway != null && (includeInactive || (tool.enabled() && gateway.enabled()));
                    })
                    .map(Snapshot::copy)
                    .toList();
        }

        public List<ToolRecord> findToolsByName(String name) {
            return toolsByName.getOrDefault(name, List.of()).stream()
                    .map(tools::get)
                    .filter(tool -> {
                        GatewayRecord gateway = gateways.get(tool.gatewayId());
                        return gateway != null && gateway.enabled() && tool.enabled();
                    })
                    .map(Snapshot::copy)
                    .toList();
        }

        private static GatewayRecord copy(GatewayRecord r) {
            return new GatewayRecord(
                    r.id(),
                    r.name(),
                    r.url(),
                    r.transport(),
                    r.authType(),
                    r.oauthConfig(),
                    r.enabled(),
                    r.visibility(),
                    r.teamId(),
                    r.ownerId(),
                    r.addHeaders(),
                    r.removeHeaders(),
                    r.createdAt(),
                    r.updatedAt(),
                    r.version(),
                    r.toolCount(),
                    r.promptCount(),
                    r.resourceCount(),
                    r.mode());
        }

        private static ToolRecord copy(ToolRecord r) {
            return new ToolRecord(
                    r.id(),
                    r.gatewayId(),
                    r.name(),
                    r.description(),
                    copy(r.inputSchema()),
                    copy(r.outputSchema()),
                    copy(r.annotations()),
                    copy(r.meta()),
                    copy(r.descriptor()),
                    r.enabled(),
                    r.visibility(),
                    r.teamId(),
                    r.ownerId(),
                    r.createdAt(),
                    r.updatedAt(),
                    r.version());
        }

        private static JsonNode copy(JsonNode value) {
            return value == null ? null : value.deepCopy();
        }
    }
}
