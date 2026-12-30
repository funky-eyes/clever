package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.mcp.McpToolListing;
import icu.funkye.clever.mcpapps.McpAppsMetadataNormalizer;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.registry.GatewayMode;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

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
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayToolSnapshotLoader.java:61",
                        failure);
                try {
                    connection.rollback();
                } catch (Exception rollback) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayToolSnapshotLoader.java:67",
                            rollback);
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
        Map<String, String> hashes = new LinkedHashMap<>();
        try (var statement = connection.prepareStatement("SELECT t.* FROM clever_tool t ORDER BY t.name,t.id");
                var rows = statement.executeQuery()) {
            while (rows.next()) {
                ToolRecord tool = JdbcRegistryRowMapper.readTool(rows);
                tools.add(tool);
                hashes.put(tool.id(), checkedHash(rows.getString("name_hash")));
            }
        }
        List<String> toolIdOrder = new ArrayList<>();
        try (var statement = connection.prepareStatement("SELECT id FROM clever_tool ORDER BY id");
                var rows = statement.executeQuery()) {
            while (rows.next()) toolIdOrder.add(rows.getString(1));
        }
        JdbcToolDiscoverySnapshotData discovery =
                JdbcToolDiscoverySnapshotData.load(connection, dataSource, cipher, capabilities);
        return new Snapshot(gateways, tools, toolIdOrder, hashes, discovery);
    }

    /** A noncanonical digest has database-collation-dependent lookup semantics. */
    static String checkedHash(String hash) {
        if (hash == null || hash.length() != 64) throw new IllegalStateException("Invalid persisted lookup hash");
        for (int i = 0; i < hash.length(); i++) {
            char c = hash.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')))
                throw new IllegalStateException("Invalid persisted lookup hash");
        }
        return hash;
    }

    /** Immutable indexed view; returned records are copied because Jackson nodes are mutable. */
    public static final class Snapshot {
        private static final McpAppsPolicy APPS_VISIBILITY = new McpAppsPolicy(true);
        private final Map<String, GatewayRecord> gateways;
        private final Map<String, ToolRecord> tools;
        private final List<McpToolListing> listedTools;
        private final List<String> gatewayOrder;
        private final List<String> toolOrder;
        private final Map<String, List<String>> toolsByName;
        private final Map<String, List<ToolAccess>> toolAccessByName;
        private final Map<String, String> toolHashes;
        private final JdbcToolDiscoverySnapshotData discovery;

        private Snapshot(
                List<GatewayRecord> gatewayRecords,
                List<ToolRecord> toolRecords,
                List<String> toolIdOrder,
                Map<String, String> toolHashes,
                JdbcToolDiscoverySnapshotData discovery) {
            this.discovery = Objects.requireNonNull(discovery);
            this.toolHashes = Map.copyOf(toolHashes);
            Map<String, GatewayRecord> gs = new LinkedHashMap<>();
            for (GatewayRecord value : gatewayRecords) gs.put(value.id(), copy(value));
            Map<String, ToolRecord> ts = new LinkedHashMap<>();
            for (ToolRecord value : toolRecords) ts.put(value.id(), copy(value));
            gateways = Map.copyOf(gs);
            tools = Map.copyOf(ts);
            gatewayOrder = List.copyOf(gs.keySet());
            toolOrder = List.copyOf(ts.keySet());
            // Preserve listing order independently of the name/hash index used for invocation.
            List<McpToolListing> listings = new ArrayList<>();
            for (ToolRecord tool : ts.values()) {
                GatewayRecord gateway = gs.get(tool.gatewayId());
                if (gateway != null && gateway.enabled() && tool.enabled() && gateway.mode() == GatewayMode.CATALOG)
                    listings.add(new McpToolListing(gateway, tool));
            }
            listedTools = List.copyOf(listings);
            Map<String, List<String>> names = new LinkedHashMap<>();
            for (String id : toolIdOrder) {
                ToolRecord tool = ts.get(id);
                if (tool != null && StableKeyHash.sha256(tool.name()).equals(toolHashes.get(id)))
                    names.computeIfAbsent(tool.name(), ignored -> new ArrayList<>())
                            .add(id);
            }
            names.replaceAll((name, ids) -> List.copyOf(ids));
            toolsByName = Map.copyOf(names);
            Map<String, List<ToolAccess>> access = new LinkedHashMap<>();
            names.forEach((name, ids) -> {
                List<ToolAccess> entries = new ArrayList<>();
                for (String id : ids) {
                    ToolRecord tool = ts.get(id);
                    GatewayRecord gateway = gs.get(tool.gatewayId());
                    if (gateway == null || !gateway.enabled() || !tool.enabled()) continue;
                    JsonNode existing = tool.descriptor() instanceof ObjectNode descriptor
                            ? descriptor.get("extensionMetadata")
                            : null;
                    JsonNode metadata = McpAppsMetadataNormalizer.normalize(existing, tool.meta());
                    entries.add(new ToolAccess(
                            tool.id(),
                            tool.gatewayId(),
                            tool.visibility(),
                            tool.teamId(),
                            tool.ownerId(),
                            APPS_VISIBILITY.modelVisible(metadata),
                            APPS_VISIBILITY.appVisible(metadata)));
                }
                access.put(name, List.copyOf(entries));
            });
            toolAccessByName = Map.copyOf(access);
        }

        public JdbcToolDiscoverySnapshotData discovery() {
            return discovery;
        }

        boolean sameData(Snapshot other) {
            if (other == null
                    || !gateways.keySet().equals(other.gateways.keySet())
                    || !tools.keySet().equals(other.tools.keySet())
                    || !gatewayOrder.equals(other.gatewayOrder)
                    || !toolOrder.equals(other.toolOrder)
                    || !toolHashes.equals(other.toolHashes)
                    || !toolsByName.equals(other.toolsByName)
                    || !discovery.sameData(other.discovery)) return false;
            for (var entry : gateways.entrySet()) {
                if (!ExactSnapshotRecords.gateway(entry.getValue(), other.gateways.get(entry.getKey()))) return false;
            }
            for (var entry : tools.entrySet()) {
                if (!ExactSnapshotRecords.tool(entry.getValue(), other.tools.get(entry.getKey()))) return false;
            }
            return true;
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

        public List<McpToolListing> listedTools() {
            return listedTools;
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

        /** Immutable authorization fields only; mutable Tool schemas and descriptors never leave the snapshot. */
        public List<ToolAccess> findToolAccessByName(String name) {
            return toolAccessByName.getOrDefault(name, List.of());
        }

        /** Compares every Tool field without exposing or copying the snapshot's mutable JSON. */
        public ToolAccess matchingToolAccess(ToolRecord expected) {
            if (expected == null) return null;
            ToolRecord current = tools.get(expected.id());
            if (current == null || !current.equals(expected)) return null;
            for (ToolAccess access : toolAccessByName.getOrDefault(current.name(), List.of())) {
                if (access.id().equals(current.id())) return access;
            }
            return null;
        }

        public record ToolAccess(
                String id,
                String gatewayId,
                Visibility visibility,
                String teamId,
                String ownerId,
                boolean modelVisible,
                boolean appVisible) {}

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
