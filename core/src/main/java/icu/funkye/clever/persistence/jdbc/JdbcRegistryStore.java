package icu.funkye.clever.persistence.jdbc;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.registry.GatewayMode;
import icu.funkye.clever.registry.GatewayPreviewMetadata;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.OptimisticLockException;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.subscriptions.NotificationEventDraft;
import icu.funkye.clever.subscriptions.NotificationEventType;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

public final class JdbcRegistryStore implements RegistryStore {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, String>> STRING_MAP = new TypeReference<>() {};
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};
    private static final String GATEWAY_SELECT =
            """
            SELECT g.*,
              (SELECT COUNT(*) FROM clever_tool t WHERE t.gateway_id=g.id AND t.enabled=TRUE) AS tool_count,
              (SELECT COUNT(*) FROM clever_prompt p WHERE p.gateway_id=g.id AND p.enabled=TRUE) AS prompt_count,
              (SELECT COUNT(*) FROM clever_resource r WHERE r.gateway_id=g.id AND r.enabled=TRUE) AS resource_count
            FROM clever_gateway g
            """;

    private final DataSource dataSource;
    private final SecretCipher secretCipher;

    public JdbcRegistryStore(DataSource dataSource, SecretCipher secretCipher) {
        this.dataSource = dataSource;
        this.secretCipher = secretCipher;
    }

    /** Standard backend authority excludes caller-supplied or routing DataSources. */
    public boolean supportsAuthoritativeVersionedDelete() {
        return JdbcStorageBackend.isAuthoritativeTransactionDomain(dataSource);
    }

    @Override
    public List<GatewayRecord> listGateways() throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(GATEWAY_SELECT + " ORDER BY g.name, g.id");
                ResultSet rs = ps.executeQuery()) {
            List<GatewayRecord> result = new ArrayList<>();
            while (rs.next()) result.add(readGateway(rs));
            return List.copyOf(result);
        }
    }

    @Override
    public Optional<GatewayRecord> getGateway(String id) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(GATEWAY_SELECT + " WHERE g.id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(readGateway(rs)) : Optional.empty();
            }
        }
    }

    /**
     * Preview must never hydrate the full Gateway row: OAuth config and
     * upstream headers are encrypted credential columns, not preview data.
     */
    @Override
    public Optional<GatewayPreviewMetadata> getGatewayPreviewMetadata(String id) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("SELECT id,name,enabled,visibility,team_id,owner_id,version,gateway_mode "
                                + "FROM clever_gateway WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                return Optional.of(new GatewayPreviewMetadata(
                        rs.getString("id"),
                        rs.getString("name"),
                        rs.getBoolean("enabled"),
                        Visibility.parse(rs.getString("visibility")),
                        rs.getString("team_id"),
                        rs.getString("owner_id"),
                        rs.getLong("version"),
                        GatewayMode.parse(rs.getString("gateway_mode"))));
            }
        }
    }

    @Override
    public GatewayRecord createGateway(GatewayRecord gateway) throws Exception {
        String sql =
                """
                INSERT INTO clever_gateway
                (id,name,url,transport,auth_type,oauth_config_enc,enabled,visibility,team_id,owner_id,add_headers_enc,remove_headers_json,
                 created_at,updated_at,version,gateway_mode)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """;
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            bindGateway(ps, gateway);
            ps.executeUpdate();
        }
        return getGateway(gateway.id()).orElseThrow();
    }

    @Override
    public GatewayRecord updateGateway(GatewayRecord gateway) throws Exception {
        return updateGatewayTransaction(gateway, false);
    }

    @Override
    public GatewayRecord updateGatewayAndEnqueueNotifications(GatewayRecord gateway) throws Exception {
        return updateGatewayTransaction(gateway, true);
    }

    @Override
    public boolean supportsTransactionalNotificationOutbox() {
        return true;
    }

    private GatewayRecord updateGatewayTransaction(GatewayRecord gateway, boolean enqueueNotifications)
            throws Exception {
        String sql =
                """
                UPDATE clever_gateway SET
                  name=?,url=?,transport=?,auth_type=?,oauth_config_enc=?,enabled=?,visibility=?,team_id=?,owner_id=?,add_headers_enc=?,
                  remove_headers_json=?,updated_at=?,gateway_mode=?,version=version+1
                WHERE id=? AND version=?
                """;
        try (Connection c = dataSource.getConnection()) {
            boolean previousAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                JdbcServerAssociationScopeGuard.ScopeVersion current =
                        JdbcServerAssociationScopeGuard.lockScopeVersion(c, "clever_gateway", gateway.id());
                if (current == null || current.version() != gateway.version()) {
                    throw new OptimisticLockException(
                            "Gateway was modified concurrently or does not exist: " + gateway.id());
                }
                // Immutable mode is a storage invariant, not only a REST API
                // validation: importers and older callers still use the
                // backward-compatible GatewayRecord constructor.
                try (PreparedStatement mode =
                        c.prepareStatement("SELECT gateway_mode FROM clever_gateway WHERE id=?")) {
                    mode.setString(1, gateway.id());
                    try (ResultSet result = mode.executeQuery()) {
                        if (!result.next() || GatewayMode.parse(result.getString(1)) != gateway.mode()) {
                            throw new OptimisticLockException(
                                    "Gateway mode cannot be changed after creation: " + gateway.id());
                        }
                    }
                }

                boolean currentEnabled = currentGatewayEnabled(c, gateway.id());

                // Children inherit the Gateway authorization boundary. Scope mutation must therefore fence the
                // same child rows used by Virtual Server association persistence before validating the target
                // audience. Keep the global lock order aligned with refresh/delete/Server association paths:
                // Gateway -> TOOL -> RESOURCE -> PROMPT.
                boolean authorizationBoundaryChanged = current.visibility() != gateway.visibility()
                        || !Objects.equals(current.teamId(), gateway.teamId())
                        || !Objects.equals(current.ownerId(), gateway.ownerId());
                if (authorizationBoundaryChanged) {
                    lockGatewayChildIds(c, "clever_tool", gateway.id());
                    lockGatewayChildIds(c, "clever_resource", gateway.id());
                    lockGatewayChildIds(c, "clever_prompt", gateway.id());

                    JdbcServerAssociationScopeGuard.validateGatewayChildScopeMutation(
                            c,
                            gateway.id(),
                            "clever_tool",
                            "tool",
                            gateway.visibility(),
                            gateway.teamId(),
                            gateway.ownerId());
                    JdbcServerAssociationScopeGuard.validateGatewayChildScopeMutation(
                            c,
                            gateway.id(),
                            "clever_resource",
                            "resource",
                            gateway.visibility(),
                            gateway.teamId(),
                            gateway.ownerId());
                    JdbcServerAssociationScopeGuard.validateGatewayChildScopeMutation(
                            c,
                            gateway.id(),
                            "clever_prompt",
                            "prompt",
                            gateway.visibility(),
                            gateway.teamId(),
                            gateway.ownerId());
                }

                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    int i = 1;
                    ps.setString(i++, gateway.name());
                    ps.setString(i++, gateway.url());
                    ps.setString(i++, gateway.transport());
                    ps.setString(i++, gateway.authType());
                    ps.setString(i++, encryptedJson(gateway.oauthConfig()));
                    ps.setBoolean(i++, gateway.enabled());
                    ps.setString(i++, gateway.visibility().wireValue());
                    setNullable(ps, i++, gateway.teamId());
                    setNullable(ps, i++, gateway.ownerId());
                    ps.setString(i++, encryptedHeaders(gateway.addHeaders()));
                    ps.setString(i++, JSON.writeValueAsString(gateway.removeHeaders()));
                    ps.setLong(i++, gateway.updatedAt());
                    ps.setString(i++, gateway.mode().wireValue());
                    ps.setString(i++, gateway.id());
                    ps.setLong(i, gateway.version());
                    if (ps.executeUpdate() != 1) {
                        throw new OptimisticLockException(
                                "Gateway was modified concurrently or does not exist: " + gateway.id());
                    }
                }

                if (authorizationBoundaryChanged) {
                    for (String table : List.of("clever_tool", "clever_resource", "clever_prompt")) {
                        try (PreparedStatement child = c.prepareStatement("UPDATE " + table
                                + " SET visibility=?,team_id=?,owner_id=?,updated_at=?,version=version+1"
                                + " WHERE gateway_id=?")) {
                            child.setString(1, gateway.visibility().wireValue());
                            setNullable(child, 2, gateway.teamId());
                            setNullable(child, 3, gateway.ownerId());
                            child.setLong(4, gateway.updatedAt());
                            child.setString(5, gateway.id());
                            child.executeUpdate();
                        }
                    }
                }
                boolean listVisibilityChanged = currentEnabled != gateway.enabled() || authorizationBoundaryChanged;
                if (enqueueNotifications && listVisibilityChanged) {
                    enqueueGatewayUpdateInvalidations(c, gateway, current, authorizationBoundaryChanged);
                }
                c.commit();
            } catch (Exception e) {
                try {
                    c.rollback();
                } catch (SQLException rollback) {
                    e.addSuppressed(rollback);
                }
                throw e;
            } finally {
                c.setAutoCommit(previousAutoCommit);
            }
        }
        return getGateway(gateway.id()).orElseThrow();
    }

    @Override
    public boolean deleteGateway(String id) throws Exception {
        return deleteGatewayTransaction(id, null, false);
    }

    @Override
    public boolean deleteGatewayIfVersion(String id, long expectedVersion) throws Exception {
        return deleteGatewayTransaction(id, expectedVersion, false);
    }

    @Override
    public boolean deleteGatewayIfVersionAndEnqueueNotifications(GatewayRecord gateway) throws Exception {
        return deleteGatewayTransaction(gateway.id(), gateway.version(), true);
    }

    private boolean deleteGatewayTransaction(String id, Long expectedVersion, boolean enqueueNotifications)
            throws Exception {
        try (Connection c = dataSource.getConnection()) {
            boolean previousAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                GatewayNotificationState current = lockGatewayNotificationState(c, id);
                if (current == null) {
                    c.rollback();
                    return false;
                }
                if (expectedVersion != null && current.version() != expectedVersion.longValue()) {
                    c.rollback();
                    return false;
                }

                // Global child lock order: TOOL -> RESOURCE -> PROMPT. JdbcServerStore uses the same order
                // before creating associations, so Gateway cascade deletion cannot race a new Server reference.
                List<String> toolIds = lockGatewayChildIds(c, "clever_tool", id);
                List<String> resourceIds = lockGatewayChildIds(c, "clever_resource", id);
                List<String> promptIds = lockGatewayChildIds(c, "clever_prompt", id);

                rejectGatewayDeleteAssociation(c, id, "tool", toolIds);
                rejectGatewayDeleteAssociation(c, id, "resource", resourceIds);
                rejectGatewayDeleteAssociation(c, id, "prompt", promptIds);

                int deleted;
                try (PreparedStatement ps = c.prepareStatement("DELETE FROM clever_gateway WHERE id=? AND version=?")) {
                    ps.setString(1, id);
                    ps.setLong(2, current.version());
                    deleted = ps.executeUpdate();
                }
                if (deleted != 1) {
                    throw new OptimisticLockException("Gateway changed concurrently before delete: " + id);
                }
                if (enqueueNotifications) {
                    long now = System.currentTimeMillis();
                    for (NotificationEventType type : List.of(
                            NotificationEventType.TOOLS_LIST_CHANGED,
                            NotificationEventType.RESOURCES_LIST_CHANGED,
                            NotificationEventType.PROMPTS_LIST_CHANGED)) {
                        JdbcNotificationJournal.enqueueOutbox(
                                c,
                                secretCipher,
                                listChangeDraft(
                                        type,
                                        id,
                                        current.visibility(),
                                        current.teamId(),
                                        current.ownerId(),
                                        Set.of(),
                                        now));
                    }
                }
                c.commit();
                return true;
            } catch (Exception e) {
                try {
                    c.rollback();
                } catch (SQLException rollback) {
                    e.addSuppressed(rollback);
                }
                throw e;
            } finally {
                c.setAutoCommit(previousAutoCommit);
            }
        }
    }

    private static boolean currentGatewayEnabled(Connection c, String gatewayId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT enabled FROM clever_gateway WHERE id=?")) {
            ps.setString(1, gatewayId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new IllegalStateException("Gateway disappeared while locked: " + gatewayId);
                return rs.getBoolean(1);
            }
        }
    }

    private static GatewayNotificationState lockGatewayNotificationState(Connection c, String gatewayId)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT version,visibility,team_id,owner_id FROM clever_gateway WHERE id=? FOR UPDATE")) {
            ps.setString(1, gatewayId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new GatewayNotificationState(
                        rs.getLong("version"), Visibility.parse(rs.getString("visibility")),
                        rs.getString("team_id"), rs.getString("owner_id"));
            }
        }
    }

    private static Long lockGatewayVersion(Connection c, String gatewayId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT version FROM clever_gateway WHERE id=? FOR UPDATE")) {
            ps.setString(1, gatewayId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    private static List<String> lockGatewayChildIds(Connection c, String table, String gatewayId) throws SQLException {
        ArrayList<String> ids = new ArrayList<>();
        // table is selected only from internal constants above.
        try (PreparedStatement ps =
                c.prepareStatement("SELECT id FROM " + table + " WHERE gateway_id=? ORDER BY id FOR UPDATE")) {
            ps.setString(1, gatewayId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) ids.add(rs.getString(1));
            }
        }
        return List.copyOf(ids);
    }

    private static void rejectGatewayDeleteAssociation(
            Connection c, String gatewayId, String entityType, List<String> entityIds)
            throws SQLException, OptimisticLockException {
        if (entityIds.isEmpty()) return;
        try (PreparedStatement ps = c.prepareStatement("SELECT server_id FROM clever_server_entity "
                + "WHERE entity_type=? AND entity_id=? ORDER BY server_id")) {
            for (String entityId : entityIds) {
                ps.setString(1, entityType);
                ps.setString(2, entityId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        throw new OptimisticLockException("Gateway cannot be deleted while Virtual Server references "
                                + entityType + ": gateway=" + gatewayId
                                + ", entity_id=" + entityId
                                + ", server=" + rs.getString(1));
                    }
                }
            }
        }
    }

    @Override
    public void replaceSnapshot(
            String gatewayId, List<ToolRecord> tools, List<ResourceRecord> resources, List<PromptRecord> prompts)
            throws Exception {
        replaceSnapshotTransaction(gatewayId, null, tools, resources, prompts, null, false, false, false);
    }

    @Override
    public void replaceSnapshotIfGatewayVersion(
            String gatewayId,
            long expectedGatewayVersion,
            List<ToolRecord> tools,
            List<ResourceRecord> resources,
            List<PromptRecord> prompts)
            throws Exception {
        replaceSnapshotTransaction(
                gatewayId, expectedGatewayVersion, tools, resources, prompts, null, false, false, false);
    }

    @Override
    public boolean replaceSnapshotIfGatewayVersionAndEnqueueNotifications(
            GatewayRecord gateway,
            long expectedGatewayVersion,
            List<ToolRecord> tools,
            List<ResourceRecord> resources,
            List<PromptRecord> prompts,
            boolean toolsChanged,
            boolean resourcesChanged,
            boolean promptsChanged)
            throws Exception {
        replaceSnapshotTransaction(
                gateway.id(),
                expectedGatewayVersion,
                tools,
                resources,
                prompts,
                gateway,
                toolsChanged,
                resourcesChanged,
                promptsChanged);
        return true;
    }

    private void replaceSnapshotTransaction(
            String gatewayId,
            Long expectedGatewayVersion,
            List<ToolRecord> tools,
            List<ResourceRecord> resources,
            List<PromptRecord> prompts,
            GatewayRecord notificationGateway,
            boolean toolsChanged,
            boolean resourcesChanged,
            boolean promptsChanged)
            throws Exception {
        // Stable-ID synchronization is deliberate. Virtual Server association tables reference child IDs;
        // deleting every child before re-inserting the same IDs would trigger ON DELETE CASCADE and silently
        // destroy those associations. Update existing rows in place, insert newly discovered rows, and delete
        // only records that actually disappeared upstream.
        //
        // Always lock the parent Gateway before children. Versioned refreshes additionally verify the
        // fetched Gateway version. Refresh, Gateway mutation/delete, and federated Server association persistence
        // all use the same Gateway -> TOOL -> RESOURCE -> PROMPT order, preventing stale restore and lock inversion.
        try (Connection c = dataSource.getConnection()) {
            boolean previousAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                Long currentVersion = lockGatewayVersion(c, gatewayId);
                if (currentVersion == null) {
                    throw new OptimisticLockException("Gateway disappeared during catalog refresh: " + gatewayId);
                }
                if (expectedGatewayVersion != null
                        && currentVersion.longValue() != expectedGatewayVersion.longValue()) {
                    throw new OptimisticLockException("Gateway changed during catalog refresh: " + gatewayId);
                }
                syncTools(c, gatewayId, tools);
                syncResources(c, gatewayId, resources);
                syncPrompts(c, gatewayId, prompts);
                if (notificationGateway != null) {
                    enqueueSnapshotInvalidations(
                            c, notificationGateway, toolsChanged, resourcesChanged, promptsChanged);
                }
                c.commit();
            } catch (Exception e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(previousAutoCommit);
            }
        }
    }

    private void enqueueGatewayUpdateInvalidations(
            Connection c,
            GatewayRecord gateway,
            JdbcServerAssociationScopeGuard.ScopeVersion previous,
            boolean authorizationBoundaryChanged)
            throws Exception {
        long now = System.currentTimeMillis();
        enqueueGatewayUpdateKind(
                c,
                gateway,
                previous,
                authorizationBoundaryChanged,
                NotificationEventType.TOOLS_LIST_CHANGED,
                "clever_tool",
                "tool",
                now);
        enqueueGatewayUpdateKind(
                c,
                gateway,
                previous,
                authorizationBoundaryChanged,
                NotificationEventType.RESOURCES_LIST_CHANGED,
                "clever_resource",
                "resource",
                now);
        enqueueGatewayUpdateKind(
                c,
                gateway,
                previous,
                authorizationBoundaryChanged,
                NotificationEventType.PROMPTS_LIST_CHANGED,
                "clever_prompt",
                "prompt",
                now);
    }

    private void enqueueGatewayUpdateKind(
            Connection c,
            GatewayRecord gateway,
            JdbcServerAssociationScopeGuard.ScopeVersion previous,
            boolean authorizationBoundaryChanged,
            NotificationEventType type,
            String table,
            String entityType,
            long now)
            throws Exception {
        GatewayChildImpact impact = activeGatewayChildImpact(c, gateway.id(), table, entityType);
        if (!impact.present()) return;
        if (authorizationBoundaryChanged) {
            JdbcNotificationJournal.enqueueOutbox(
                    c,
                    secretCipher,
                    listChangeDraft(
                            type,
                            gateway.id(),
                            previous.visibility(),
                            previous.teamId(),
                            previous.ownerId(),
                            impact.serverIds(),
                            now));
        }
        JdbcNotificationJournal.enqueueOutbox(
                c,
                secretCipher,
                listChangeDraft(
                        type,
                        gateway.id(),
                        gateway.visibility(),
                        gateway.teamId(),
                        gateway.ownerId(),
                        impact.serverIds(),
                        now));
    }

    private static GatewayChildImpact activeGatewayChildImpact(
            Connection c, String gatewayId, String table, String entityType) throws SQLException {
        boolean present;
        try (PreparedStatement ps =
                c.prepareStatement("SELECT 1 FROM " + table + " WHERE gateway_id=? AND enabled=TRUE")) {
            ps.setString(1, gatewayId);
            ps.setMaxRows(1);
            try (ResultSet rs = ps.executeQuery()) {
                present = rs.next();
            }
        }
        if (!present) return new GatewayChildImpact(false, Set.of());

        java.util.LinkedHashSet<String> serverIds = new java.util.LinkedHashSet<>();
        String sql = "SELECT DISTINCT se.server_id FROM clever_server_entity se JOIN " + table
                + " child ON child.id=se.entity_id"
                + " WHERE se.entity_type=? AND child.gateway_id=? AND child.enabled=TRUE ORDER BY se.server_id";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, entityType);
            ps.setString(2, gatewayId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) serverIds.add(rs.getString(1));
            }
        }
        return new GatewayChildImpact(true, Set.copyOf(serverIds));
    }

    private void enqueueSnapshotInvalidations(
            Connection c, GatewayRecord gateway, boolean toolsChanged, boolean resourcesChanged, boolean promptsChanged)
            throws Exception {
        long now = System.currentTimeMillis();
        if (toolsChanged) {
            JdbcNotificationJournal.enqueueOutbox(
                    c,
                    secretCipher,
                    listChangeDraft(
                            NotificationEventType.TOOLS_LIST_CHANGED,
                            gateway,
                            associatedServerIds(c, gateway.id(), "tool"),
                            now));
        }
        if (resourcesChanged) {
            JdbcNotificationJournal.enqueueOutbox(
                    c,
                    secretCipher,
                    listChangeDraft(
                            NotificationEventType.RESOURCES_LIST_CHANGED,
                            gateway,
                            associatedServerIds(c, gateway.id(), "resource"),
                            now));
        }
        if (promptsChanged) {
            JdbcNotificationJournal.enqueueOutbox(
                    c,
                    secretCipher,
                    listChangeDraft(
                            NotificationEventType.PROMPTS_LIST_CHANGED,
                            gateway,
                            associatedServerIds(c, gateway.id(), "prompt"),
                            now));
        }
    }

    private static NotificationEventDraft listChangeDraft(
            NotificationEventType type, GatewayRecord gateway, Set<String> serverIds, long now) {
        return listChangeDraft(
                type, gateway.id(), gateway.visibility(), gateway.teamId(), gateway.ownerId(), serverIds, now);
    }

    private static NotificationEventDraft listChangeDraft(
            NotificationEventType type,
            String gatewayId,
            Visibility visibility,
            String teamId,
            String ownerId,
            Set<String> serverIds,
            long now) {
        return new NotificationEventDraft(
                type,
                type.defaultPermission(),
                visibility,
                teamId,
                ownerId,
                null,
                gatewayId,
                null,
                null,
                serverIds,
                null,
                now);
    }

    private static Set<String> associatedServerIds(Connection c, String gatewayId, String entityType)
            throws SQLException {
        String table =
                switch (entityType) {
                    case "tool" -> "clever_tool";
                    case "resource" -> "clever_resource";
                    case "prompt" -> "clever_prompt";
                    default -> throw new IllegalArgumentException("Unsupported federated entity type: " + entityType);
                };
        java.util.LinkedHashSet<String> result = new java.util.LinkedHashSet<>();
        String sql = "SELECT DISTINCT se.server_id FROM clever_server_entity se JOIN " + table
                + " child ON child.id=se.entity_id WHERE se.entity_type=? AND child.gateway_id=? ORDER BY se.server_id";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, entityType);
            ps.setString(2, gatewayId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) result.add(rs.getString(1));
            }
        }
        return Set.copyOf(result);
    }

    @Override
    public List<ToolRecord> listTools() throws Exception {
        return listTools(false);
    }

    @Override
    public List<ToolRecord> listTools(boolean includeInactive) throws Exception {
        String where = includeInactive ? "" : " WHERE t.enabled=TRUE AND g.enabled=TRUE";
        return queryTools(
                "SELECT t.* FROM clever_tool t JOIN clever_gateway g ON g.id=t.gateway_id" + where
                        + " ORDER BY t.name,t.id",
                null);
    }

    @Override
    public Optional<ToolRecord> getTool(String id) throws Exception {
        List<ToolRecord> values = queryTools("SELECT t.* FROM clever_tool t WHERE t.id=?", id);
        return values.isEmpty() ? Optional.empty() : Optional.of(values.getFirst());
    }

    @Override
    public List<ResourceRecord> listResources() throws Exception {
        return listResources(false);
    }

    @Override
    public Optional<ResourceRecord> getResource(String id) throws Exception {
        List<ResourceRecord> values = queryResources("SELECT r.* FROM clever_resource r WHERE r.id=?", id);
        return values.isEmpty() ? Optional.empty() : Optional.of(values.getFirst());
    }

    @Override
    public List<ResourceRecord> listResources(boolean includeInactive) throws Exception {
        String where = includeInactive ? "" : " WHERE r.enabled=TRUE AND g.enabled=TRUE";
        return queryResources(
                "SELECT r.* FROM clever_resource r JOIN clever_gateway g ON g.id=r.gateway_id" + where
                        + " ORDER BY r.uri,r.id",
                null);
    }

    @Override
    public List<PromptRecord> listPrompts() throws Exception {
        return listPrompts(false);
    }

    @Override
    public Optional<PromptRecord> getPrompt(String id) throws Exception {
        List<PromptRecord> values = queryPrompts("SELECT p.* FROM clever_prompt p WHERE p.id=?", id);
        return values.isEmpty() ? Optional.empty() : Optional.of(values.getFirst());
    }

    @Override
    public List<PromptRecord> listPrompts(boolean includeInactive) throws Exception {
        String where = includeInactive ? "" : " WHERE p.enabled=TRUE AND g.enabled=TRUE";
        return queryPrompts(
                "SELECT p.* FROM clever_prompt p JOIN clever_gateway g ON g.id=p.gateway_id" + where
                        + " ORDER BY p.name,p.id",
                null);
    }

    @Override
    public List<ToolRecord> findToolsByName(String name) throws Exception {
        return queryTools(
                        "SELECT t.* FROM clever_tool t JOIN clever_gateway g ON g.id=t.gateway_id "
                                + "WHERE t.enabled=TRUE AND g.enabled=TRUE AND t.name_hash=? ORDER BY t.id",
                        StableKeyHash.sha256(name))
                .stream()
                .filter(value -> value.name().equals(name))
                .toList();
    }

    @Override
    public List<ResourceRecord> findResourcesByUri(String uri) throws Exception {
        return findResourcesByUri(uri, false);
    }

    @Override
    public List<ResourceRecord> findResourcesByUri(String uri, boolean includeInactive) throws Exception {
        String sql = includeInactive
                ? "SELECT r.* FROM clever_resource r WHERE r.uri_hash=? ORDER BY r.id"
                : "SELECT r.* FROM clever_resource r JOIN clever_gateway g ON g.id=r.gateway_id "
                        + "WHERE r.enabled=TRUE AND g.enabled=TRUE AND r.uri_hash=? ORDER BY r.id";
        return queryResources(sql, StableKeyHash.sha256(uri)).stream()
                .filter(value -> value.uri().equals(uri))
                .toList();
    }

    @Override
    public List<PromptRecord> findPromptsByName(String name) throws Exception {
        return queryPrompts(
                        "SELECT p.* FROM clever_prompt p JOIN clever_gateway g ON g.id=p.gateway_id "
                                + "WHERE p.enabled=TRUE AND g.enabled=TRUE AND p.name_hash=? ORDER BY p.id",
                        StableKeyHash.sha256(name))
                .stream()
                .filter(value -> value.name().equals(name))
                .toList();
    }

    private GatewayRecord readGateway(ResultSet rs) throws Exception {
        String encrypted = rs.getString("add_headers_enc");
        Map<String, String> addHeaders = Map.of();
        if (encrypted != null && !encrypted.isBlank()) {
            addHeaders = JSON.readValue(secretCipher.decrypt(encrypted), STRING_MAP);
        }
        List<String> removeHeaders = JSON.readValue(rs.getString("remove_headers_json"), STRING_LIST);
        JsonNode oauthConfig = decryptedJson(rs.getString("oauth_config_enc"));
        return new GatewayRecord(
                rs.getString("id"),
                rs.getString("name"),
                rs.getString("url"),
                rs.getString("transport"),
                rs.getString("auth_type"),
                oauthConfig,
                rs.getBoolean("enabled"),
                Visibility.parse(rs.getString("visibility")),
                rs.getString("team_id"),
                rs.getString("owner_id"),
                addHeaders,
                removeHeaders,
                rs.getLong("created_at"),
                rs.getLong("updated_at"),
                rs.getLong("version"),
                rs.getInt("tool_count"),
                rs.getInt("prompt_count"),
                rs.getInt("resource_count"),
                GatewayMode.parse(rs.getString("gateway_mode")));
    }

    private void bindGateway(PreparedStatement ps, GatewayRecord gateway) throws Exception {
        int i = 1;
        ps.setString(i++, gateway.id());
        ps.setString(i++, gateway.name());
        ps.setString(i++, gateway.url());
        ps.setString(i++, gateway.transport());
        ps.setString(i++, gateway.authType());
        ps.setString(i++, encryptedJson(gateway.oauthConfig()));
        ps.setBoolean(i++, gateway.enabled());
        ps.setString(i++, gateway.visibility().wireValue());
        setNullable(ps, i++, gateway.teamId());
        setNullable(ps, i++, gateway.ownerId());
        ps.setString(i++, encryptedHeaders(gateway.addHeaders()));
        ps.setString(i++, JSON.writeValueAsString(gateway.removeHeaders()));
        ps.setLong(i++, gateway.createdAt());
        ps.setLong(i++, gateway.updatedAt());
        ps.setLong(i++, gateway.version());
        ps.setString(i, gateway.mode().wireValue());
    }

    private String encryptedHeaders(Map<String, String> headers) throws Exception {
        if (headers == null || headers.isEmpty()) return null;
        return secretCipher.encrypt(JSON.writeValueAsString(headers));
    }

    private String encryptedJson(JsonNode value) throws Exception {
        if (value == null || value.isNull() || value.isEmpty()) return null;
        return secretCipher.encrypt(JSON.writeValueAsString(value));
    }

    private JsonNode decryptedJson(String encrypted) throws Exception {
        if (encrypted == null || encrypted.isBlank()) return null;
        return JSON.readTree(secretCipher.decrypt(encrypted));
    }

    private static void syncTools(Connection c, String gatewayId, List<ToolRecord> tools) throws Exception {
        Map<String, ToolRecord> existing = loadTools(c, gatewayId);
        Set<String> incoming = new HashSet<>();
        String update =
                """
                UPDATE clever_tool SET name=?,name_hash=?,description=?,input_schema=?,output_schema=?,annotations=?,meta=?,descriptor_json=?,enabled=?,
                  visibility=?,team_id=?,owner_id=?,updated_at=?,version=version+1
                WHERE id=? AND gateway_id=?
                """;
        String insert =
                """
                INSERT INTO clever_tool
                (id,gateway_id,name,name_hash,description,input_schema,output_schema,annotations,meta,descriptor_json,enabled,visibility,
                 team_id,owner_id,created_at,updated_at,version) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """;
        try (PreparedStatement up = c.prepareStatement(update);
                PreparedStatement in = c.prepareStatement(insert)) {
            for (ToolRecord r : tools) {
                if (!gatewayId.equals(r.gatewayId()))
                    throw new IllegalArgumentException("Tool gateway mismatch: " + r.id());
                if (!incoming.add(r.id()))
                    throw new IllegalArgumentException("Duplicate tool id in snapshot: " + r.id());
                ToolRecord current = existing.get(r.id());
                if (current != null && sameToolContent(current, r)) continue;
                if (current == null) {
                    bindToolInsert(in, r);
                    continue;
                }
                int i = 1;
                up.setString(i++, r.name());
                up.setString(i++, StableKeyHash.sha256(r.name()));
                setNullable(up, i++, r.description());
                up.setString(i++, json(r.inputSchema()));
                setNullable(up, i++, jsonNullable(r.outputSchema()));
                setNullable(up, i++, jsonNullable(r.annotations()));
                setNullable(up, i++, jsonNullable(r.meta()));
                setNullable(up, i++, jsonNullable(r.descriptor()));
                up.setBoolean(i++, r.enabled());
                up.setString(i++, r.visibility().wireValue());
                setNullable(up, i++, r.teamId());
                setNullable(up, i++, r.ownerId());
                up.setLong(i++, r.updatedAt());
                up.setString(i++, r.id());
                up.setString(i, gatewayId);
                if (up.executeUpdate() != 1)
                    throw new IllegalStateException("Tool disappeared during snapshot sync: " + r.id());
            }
        }
        deleteMissing(c, "clever_tool", "tool", gatewayId, incoming);
    }

    private static void syncResources(Connection c, String gatewayId, List<ResourceRecord> resources) throws Exception {
        Map<String, ResourceRecord> existing = loadResources(c, gatewayId);
        Set<String> incoming = new HashSet<>();
        String update =
                """
                UPDATE clever_resource SET uri=?,uri_hash=?,name=?,description=?,mime_type=?,meta=?,descriptor_json=?,enabled=?,visibility=?,team_id=?,
                  owner_id=?,updated_at=?,version=version+1 WHERE id=? AND gateway_id=?
                """;
        String insert =
                """
                INSERT INTO clever_resource
                (id,gateway_id,uri,uri_hash,name,description,mime_type,meta,descriptor_json,enabled,visibility,team_id,owner_id,created_at,updated_at,version)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """;
        try (PreparedStatement up = c.prepareStatement(update);
                PreparedStatement in = c.prepareStatement(insert)) {
            for (ResourceRecord r : resources) {
                if (!gatewayId.equals(r.gatewayId()))
                    throw new IllegalArgumentException("Resource gateway mismatch: " + r.id());
                if (!incoming.add(r.id()))
                    throw new IllegalArgumentException("Duplicate resource id in snapshot: " + r.id());
                ResourceRecord current = existing.get(r.id());
                if (current != null && sameResourceContent(current, r)) continue;
                if (current == null) {
                    bindResourceInsert(in, r);
                    continue;
                }
                int i = 1;
                up.setString(i++, r.uri());
                up.setString(i++, StableKeyHash.sha256(r.uri()));
                setNullable(up, i++, r.name());
                setNullable(up, i++, r.description());
                setNullable(up, i++, r.mimeType());
                setNullable(up, i++, jsonNullable(r.meta()));
                setNullable(up, i++, jsonNullable(r.descriptor()));
                up.setBoolean(i++, r.enabled());
                up.setString(i++, r.visibility().wireValue());
                setNullable(up, i++, r.teamId());
                setNullable(up, i++, r.ownerId());
                up.setLong(i++, r.updatedAt());
                up.setString(i++, r.id());
                up.setString(i, gatewayId);
                if (up.executeUpdate() != 1)
                    throw new IllegalStateException("Resource disappeared during snapshot sync: " + r.id());
            }
        }
        deleteMissing(c, "clever_resource", "resource", gatewayId, incoming);
    }

    private static void syncPrompts(Connection c, String gatewayId, List<PromptRecord> prompts) throws Exception {
        Map<String, PromptRecord> existing = loadPrompts(c, gatewayId);
        Set<String> incoming = new HashSet<>();
        String update =
                """
                UPDATE clever_prompt SET name=?,name_hash=?,description=?,arguments_json=?,meta=?,descriptor_json=?,enabled=?,visibility=?,team_id=?,owner_id=?,
                  updated_at=?,version=version+1 WHERE id=? AND gateway_id=?
                """;
        String insert =
                """
                INSERT INTO clever_prompt
                (id,gateway_id,name,name_hash,description,arguments_json,meta,descriptor_json,enabled,visibility,team_id,owner_id,created_at,updated_at,version)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """;
        try (PreparedStatement up = c.prepareStatement(update);
                PreparedStatement in = c.prepareStatement(insert)) {
            for (PromptRecord r : prompts) {
                if (!gatewayId.equals(r.gatewayId()))
                    throw new IllegalArgumentException("Prompt gateway mismatch: " + r.id());
                if (!incoming.add(r.id()))
                    throw new IllegalArgumentException("Duplicate prompt id in snapshot: " + r.id());
                PromptRecord current = existing.get(r.id());
                if (current != null && samePromptContent(current, r)) continue;
                if (current == null) {
                    bindPromptInsert(in, r);
                    continue;
                }
                int i = 1;
                up.setString(i++, r.name());
                up.setString(i++, StableKeyHash.sha256(r.name()));
                setNullable(up, i++, r.description());
                up.setString(i++, json(r.arguments()));
                setNullable(up, i++, jsonNullable(r.meta()));
                setNullable(up, i++, jsonNullable(r.descriptor()));
                up.setBoolean(i++, r.enabled());
                up.setString(i++, r.visibility().wireValue());
                setNullable(up, i++, r.teamId());
                setNullable(up, i++, r.ownerId());
                up.setLong(i++, r.updatedAt());
                up.setString(i++, r.id());
                up.setString(i, gatewayId);
                if (up.executeUpdate() != 1)
                    throw new IllegalStateException("Prompt disappeared during snapshot sync: " + r.id());
            }
        }
        deleteMissing(c, "clever_prompt", "prompt", gatewayId, incoming);
    }

    /**
     * Snapshot synchronization locks the parent Gateway first, then existing federated children in deterministic
     * entity-type/id order. JdbcServerStore uses the same parent-before-child protocol before writing federated
     * associations, so refresh/update/delete and Server association mutations cannot observe or create half-applied
     * catalog state or introduce a lock-order inversion.
     */
    private static Map<String, ToolRecord> loadTools(Connection c, String gatewayId) throws Exception {
        Map<String, ToolRecord> result = new HashMap<>();
        try (PreparedStatement ps =
                c.prepareStatement("SELECT * FROM clever_tool WHERE gateway_id=? ORDER BY id FOR UPDATE")) {
            ps.setString(1, gatewayId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ToolRecord value = readTool(rs);
                    result.put(value.id(), value);
                }
            }
        }
        return result;
    }

    private static Map<String, ResourceRecord> loadResources(Connection c, String gatewayId) throws Exception {
        Map<String, ResourceRecord> result = new HashMap<>();
        try (PreparedStatement ps =
                c.prepareStatement("SELECT * FROM clever_resource WHERE gateway_id=? ORDER BY id FOR UPDATE")) {
            ps.setString(1, gatewayId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ResourceRecord value = readResource(rs);
                    result.put(value.id(), value);
                }
            }
        }
        return result;
    }

    private static Map<String, PromptRecord> loadPrompts(Connection c, String gatewayId) throws Exception {
        Map<String, PromptRecord> result = new HashMap<>();
        try (PreparedStatement ps =
                c.prepareStatement("SELECT * FROM clever_prompt WHERE gateway_id=? ORDER BY id FOR UPDATE")) {
            ps.setString(1, gatewayId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    PromptRecord value = readPrompt(rs);
                    result.put(value.id(), value);
                }
            }
        }
        return result;
    }

    private static boolean sameToolContent(ToolRecord left, ToolRecord right) {
        return Objects.equals(left.gatewayId(), right.gatewayId())
                && Objects.equals(left.name(), right.name())
                && Objects.equals(left.description(), right.description())
                && Objects.equals(left.inputSchema(), right.inputSchema())
                && Objects.equals(left.outputSchema(), right.outputSchema())
                && Objects.equals(left.annotations(), right.annotations())
                && Objects.equals(left.meta(), right.meta())
                && Objects.equals(left.descriptor(), right.descriptor())
                && left.enabled() == right.enabled()
                && left.visibility() == right.visibility()
                && Objects.equals(left.teamId(), right.teamId())
                && Objects.equals(left.ownerId(), right.ownerId());
    }

    private static boolean sameResourceContent(ResourceRecord left, ResourceRecord right) {
        return Objects.equals(left.gatewayId(), right.gatewayId())
                && Objects.equals(left.uri(), right.uri())
                && Objects.equals(left.name(), right.name())
                && Objects.equals(left.description(), right.description())
                && Objects.equals(left.mimeType(), right.mimeType())
                && Objects.equals(left.meta(), right.meta())
                && Objects.equals(left.descriptor(), right.descriptor())
                && left.enabled() == right.enabled()
                && left.visibility() == right.visibility()
                && Objects.equals(left.teamId(), right.teamId())
                && Objects.equals(left.ownerId(), right.ownerId());
    }

    private static boolean samePromptContent(PromptRecord left, PromptRecord right) {
        return Objects.equals(left.gatewayId(), right.gatewayId())
                && Objects.equals(left.name(), right.name())
                && Objects.equals(left.description(), right.description())
                && Objects.equals(left.arguments(), right.arguments())
                && Objects.equals(left.meta(), right.meta())
                && Objects.equals(left.descriptor(), right.descriptor())
                && left.enabled() == right.enabled()
                && left.visibility() == right.visibility()
                && Objects.equals(left.teamId(), right.teamId())
                && Objects.equals(left.ownerId(), right.ownerId());
    }

    private static void deleteMissing(
            Connection c, String table, String entityType, String gatewayId, java.util.Set<String> incoming)
            throws SQLException {
        // Missing upstream children must serialize with Virtual Server association creation on the same
        // child row. Referenced children become disabled tombstones instead of dangling associations;
        // unreferenced children are physically removed.
        record ExistingChild(String id, boolean enabled) {}
        java.util.ArrayList<ExistingChild> existing = new java.util.ArrayList<>();
        try (PreparedStatement ps =
                c.prepareStatement("SELECT id,enabled FROM " + table + " WHERE gateway_id=? ORDER BY id FOR UPDATE")) {
            ps.setString(1, gatewayId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) existing.add(new ExistingChild(rs.getString("id"), rs.getBoolean("enabled")));
            }
        }

        long now = System.currentTimeMillis();
        try (PreparedStatement associated =
                        c.prepareStatement("SELECT 1 FROM clever_server_entity WHERE entity_type=? AND entity_id=?");
                PreparedStatement tombstone =
                        c.prepareStatement("UPDATE " + table + " SET enabled=FALSE,updated_at=?,version=version+1 "
                                + "WHERE gateway_id=? AND id=? AND enabled=TRUE");
                PreparedStatement delete =
                        c.prepareStatement("DELETE FROM " + table + " WHERE gateway_id=? AND id=?")) {
            for (ExistingChild child : existing) {
                if (incoming.contains(child.id())) continue;

                associated.setString(1, entityType);
                associated.setString(2, child.id());
                boolean referenced;
                try (ResultSet rs = associated.executeQuery()) {
                    referenced = rs.next();
                }

                if (referenced) {
                    if (child.enabled()) {
                        tombstone.setLong(1, now);
                        tombstone.setString(2, gatewayId);
                        tombstone.setString(3, child.id());
                        if (tombstone.executeUpdate() != 1) {
                            throw new SQLException(
                                    "Federated child changed while tombstoning missing snapshot entity: " + child.id());
                        }
                    }
                    continue;
                }

                delete.setString(1, gatewayId);
                delete.setString(2, child.id());
                if (delete.executeUpdate() != 1) {
                    throw new SQLException(
                            "Federated child changed while deleting missing snapshot entity: " + child.id());
                }
            }
        }
    }

    private static void bindToolInsert(PreparedStatement ps, ToolRecord r) throws Exception {
        int i = 1;
        ps.setString(i++, r.id());
        ps.setString(i++, r.gatewayId());
        ps.setString(i++, r.name());
        ps.setString(i++, StableKeyHash.sha256(r.name()));
        setNullable(ps, i++, r.description());
        ps.setString(i++, json(r.inputSchema()));
        setNullable(ps, i++, jsonNullable(r.outputSchema()));
        setNullable(ps, i++, jsonNullable(r.annotations()));
        setNullable(ps, i++, jsonNullable(r.meta()));
        setNullable(ps, i++, jsonNullable(r.descriptor()));
        ps.setBoolean(i++, r.enabled());
        ps.setString(i++, r.visibility().wireValue());
        setNullable(ps, i++, r.teamId());
        setNullable(ps, i++, r.ownerId());
        ps.setLong(i++, r.createdAt());
        ps.setLong(i++, r.updatedAt());
        ps.setLong(i, r.version());
        ps.executeUpdate();
    }

    private static void bindResourceInsert(PreparedStatement ps, ResourceRecord r) throws Exception {
        int i = 1;
        ps.setString(i++, r.id());
        ps.setString(i++, r.gatewayId());
        ps.setString(i++, r.uri());
        ps.setString(i++, StableKeyHash.sha256(r.uri()));
        setNullable(ps, i++, r.name());
        setNullable(ps, i++, r.description());
        setNullable(ps, i++, r.mimeType());
        setNullable(ps, i++, jsonNullable(r.meta()));
        setNullable(ps, i++, jsonNullable(r.descriptor()));
        ps.setBoolean(i++, r.enabled());
        ps.setString(i++, r.visibility().wireValue());
        setNullable(ps, i++, r.teamId());
        setNullable(ps, i++, r.ownerId());
        ps.setLong(i++, r.createdAt());
        ps.setLong(i++, r.updatedAt());
        ps.setLong(i, r.version());
        ps.executeUpdate();
    }

    private static void bindPromptInsert(PreparedStatement ps, PromptRecord r) throws Exception {
        int i = 1;
        ps.setString(i++, r.id());
        ps.setString(i++, r.gatewayId());
        ps.setString(i++, r.name());
        ps.setString(i++, StableKeyHash.sha256(r.name()));
        setNullable(ps, i++, r.description());
        ps.setString(i++, json(r.arguments()));
        setNullable(ps, i++, jsonNullable(r.meta()));
        setNullable(ps, i++, jsonNullable(r.descriptor()));
        ps.setBoolean(i++, r.enabled());
        ps.setString(i++, r.visibility().wireValue());
        setNullable(ps, i++, r.teamId());
        setNullable(ps, i++, r.ownerId());
        ps.setLong(i++, r.createdAt());
        ps.setLong(i++, r.updatedAt());
        ps.setLong(i, r.version());
        ps.executeUpdate();
    }

    private List<ToolRecord> queryTools(String sql, String parameter) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            if (parameter != null) ps.setString(1, parameter);
            try (ResultSet rs = ps.executeQuery()) {
                List<ToolRecord> result = new ArrayList<>();
                while (rs.next()) result.add(readTool(rs));
                return List.copyOf(result);
            }
        }
    }

    private List<ResourceRecord> queryResources(String sql, String parameter) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            if (parameter != null) ps.setString(1, parameter);
            try (ResultSet rs = ps.executeQuery()) {
                List<ResourceRecord> result = new ArrayList<>();
                while (rs.next()) result.add(readResource(rs));
                return List.copyOf(result);
            }
        }
    }

    private List<PromptRecord> queryPrompts(String sql, String parameter) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            if (parameter != null) ps.setString(1, parameter);
            try (ResultSet rs = ps.executeQuery()) {
                List<PromptRecord> result = new ArrayList<>();
                while (rs.next()) result.add(readPrompt(rs));
                return List.copyOf(result);
            }
        }
    }

    private static ToolRecord readTool(ResultSet rs) throws Exception {
        return new ToolRecord(
                rs.getString("id"),
                rs.getString("gateway_id"),
                rs.getString("name"),
                rs.getString("description"),
                parse(rs.getString("input_schema")),
                parseNullable(rs.getString("output_schema")),
                parseNullable(rs.getString("annotations")),
                parseNullable(rs.getString("meta")),
                parseNullable(rs.getString("descriptor_json")),
                rs.getBoolean("enabled"),
                Visibility.parse(rs.getString("visibility")),
                rs.getString("team_id"),
                rs.getString("owner_id"),
                rs.getLong("created_at"),
                rs.getLong("updated_at"),
                rs.getLong("version"));
    }

    private static ResourceRecord readResource(ResultSet rs) throws Exception {
        return new ResourceRecord(
                rs.getString("id"),
                rs.getString("gateway_id"),
                rs.getString("uri"),
                rs.getString("name"),
                rs.getString("description"),
                rs.getString("mime_type"),
                parseNullable(rs.getString("meta")),
                parseNullable(rs.getString("descriptor_json")),
                rs.getBoolean("enabled"),
                Visibility.parse(rs.getString("visibility")),
                rs.getString("team_id"),
                rs.getString("owner_id"),
                rs.getLong("created_at"),
                rs.getLong("updated_at"),
                rs.getLong("version"));
    }

    private static PromptRecord readPrompt(ResultSet rs) throws Exception {
        return new PromptRecord(
                rs.getString("id"),
                rs.getString("gateway_id"),
                rs.getString("name"),
                rs.getString("description"),
                parse(rs.getString("arguments_json")),
                parseNullable(rs.getString("meta")),
                parseNullable(rs.getString("descriptor_json")),
                rs.getBoolean("enabled"),
                Visibility.parse(rs.getString("visibility")),
                rs.getString("team_id"),
                rs.getString("owner_id"),
                rs.getLong("created_at"),
                rs.getLong("updated_at"),
                rs.getLong("version"));
    }

    private static String json(JsonNode node) throws Exception {
        return JSON.writeValueAsString(node == null ? JSON.createObjectNode() : node);
    }

    private static String jsonNullable(JsonNode node) throws Exception {
        return node == null || node.isNull() || node.isMissingNode() ? null : JSON.writeValueAsString(node);
    }

    private static JsonNode parse(String value) throws Exception {
        return JSON.readTree(value);
    }

    private static JsonNode parseNullable(String value) throws Exception {
        return value == null ? null : JSON.readTree(value);
    }

    private static void setNullable(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) ps.setNull(index, Types.VARCHAR);
        else ps.setString(index, value);
    }

    private record GatewayChildImpact(boolean present, Set<String> serverIds) {}

    private record GatewayNotificationState(long version, Visibility visibility, String teamId, String ownerId) {}
}
