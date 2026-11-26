package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.localcatalog.LocalCatalogBatchStore;
import icu.funkye.clever.localcatalog.LocalCatalogStore;
import icu.funkye.clever.localcatalog.LocalPromptRecord;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.localcatalog.LocalToolRecord;
import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.servers.ServerAssociationPolicy;
import icu.funkye.clever.subscriptions.NotificationEventDraft;
import icu.funkye.clever.subscriptions.NotificationEventType;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Portable JDBC implementation of the locally-authored catalog. */
public final class JdbcLocalCatalogStore implements LocalCatalogStore, LocalCatalogBatchStore {
    private static final ObjectMapper JSON = JsonMapper.builderWithJackson2Defaults()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();
    private static final String INSERT_TOOL_SQL =
            """
            INSERT INTO clever_local_tool
            (id,name,name_hash,display_name,url,request_type,description,headers_enc,input_schema,output_schema,
             annotations_json,extension_metadata_json,jsonpath_filter,tags_json,auth_type,auth_config_enc,rate_limit,timeout_ms,
             base_url,path_template,query_mapping_json,header_mapping_json,cookie_mapping_json,body_mode,
             body_argument,body_content_type,expose_passthrough,allowlist_json,
             plugin_chain_pre_json,plugin_chain_post_json,enabled,visibility,team_id,owner_id,created_at,updated_at,version)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """;
    private static final String UPDATE_TOOL_SQL =
            """
            UPDATE clever_local_tool SET
            name=?,name_hash=?,display_name=?,url=?,request_type=?,description=?,headers_enc=?,input_schema=?,
            output_schema=?,annotations_json=?,extension_metadata_json=?,jsonpath_filter=?,tags_json=?,auth_type=?,auth_config_enc=?,
            rate_limit=?,timeout_ms=?,base_url=?,path_template=?,query_mapping_json=?,header_mapping_json=?,
            cookie_mapping_json=?,body_mode=?,body_argument=?,body_content_type=?,expose_passthrough=?,
            allowlist_json=?,plugin_chain_pre_json=?,plugin_chain_post_json=?,
            enabled=?,visibility=?,team_id=?,owner_id=?,updated_at=?,version=version+1
            WHERE id=? AND version=?
            """;
    private final DataSource dataSource;

    boolean usesDataSource(DataSource candidate) {
        return dataSource == candidate;
    }

    private final SecretCipher secretCipher;

    public JdbcLocalCatalogStore(DataSource dataSource, SecretCipher secretCipher) {
        this.dataSource = dataSource;
        this.secretCipher = secretCipher;
    }

    @Override
    public List<LocalToolRecord> listTools(boolean includeInactive) throws Exception {
        String sql = "SELECT * FROM clever_local_tool" + (includeInactive ? "" : " WHERE enabled=TRUE")
                + " ORDER BY name,id";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            ArrayList<LocalToolRecord> result = new ArrayList<>();
            while (rs.next()) result.add(readTool(rs));
            return List.copyOf(result);
        }
    }

    @Override
    public Optional<LocalToolRecord> getTool(String id) throws Exception {
        return oneTool("SELECT * FROM clever_local_tool WHERE id=?", id, null);
    }

    @Override
    public Optional<LocalToolRecord> findToolByName(String name) throws Exception {
        return oneTool("SELECT * FROM clever_local_tool WHERE name_hash=?", StableKeyHash.sha256(name), name);
    }

    @Override
    public boolean supportsTransactionalToolNotifications() {
        return true;
    }

    @Override
    public LocalToolRecord createTool(LocalToolRecord tool) throws Exception {
        try (Connection c = dataSource.getConnection()) {
            insertTool(c, tool);
        }
        return getTool(tool.id()).orElseThrow();
    }

    @Override
    public LocalToolRecord createToolAndEnqueueNotification(LocalToolRecord tool) throws Exception {
        try (Connection c = dataSource.getConnection()) {
            boolean originalAutoCommit = c.getAutoCommit();
            try {
                if (originalAutoCommit) c.setAutoCommit(false);
                insertTool(c, tool);
                enqueueToolInvalidation(c, tool, associatedServerIds(c, "tool", tool.id()));
                c.commit();
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:115", e);
                try {
                    c.rollback();
                } catch (SQLException rollback) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:120",
                            rollback);
                    e.addSuppressed(rollback);
                }
                throw e;
            } finally {
                if (originalAutoCommit) {
                    try {
                        c.setAutoCommit(true);
                    } catch (SQLException ignored) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:131",
                                ignored);
                    }
                }
            }
        }
        return getTool(tool.id()).orElseThrow();
    }

    @Override
    public LocalToolRecord updateTool(LocalToolRecord tool, long expectedVersion) throws Exception {
        try (Connection c = dataSource.getConnection()) {
            boolean originalAutoCommit = c.getAutoCommit();
            try {
                if (originalAutoCommit) c.setAutoCommit(false);
                updateTool(c, tool, expectedVersion);
                c.commit();
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:150", e);
                try {
                    c.rollback();
                } catch (SQLException rollback) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:155",
                            rollback);
                    e.addSuppressed(rollback);
                }
                throw e;
            } finally {
                if (originalAutoCommit) {
                    try {
                        c.setAutoCommit(true);
                    } catch (SQLException ignored) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:166",
                                ignored);
                    }
                }
            }
        }
        return getTool(tool.id()).orElseThrow();
    }

    @Override
    public LocalToolRecord updateToolAndEnqueueNotification(LocalToolRecord tool, long expectedVersion)
            throws Exception {
        try (Connection c = dataSource.getConnection()) {
            boolean originalAutoCommit = c.getAutoCommit();
            try {
                if (originalAutoCommit) c.setAutoCommit(false);
                LocalToolRecord previous = lockTool(c, tool.id());
                if (previous == null || previous.version() != expectedVersion) {
                    throw versionConflict("tool", tool.id(), expectedVersion);
                }
                updateTool(c, tool, expectedVersion);
                Set<String> serverIds = associatedServerIds(c, "tool", tool.id());
                if (scopeChanged(previous, tool)) {
                    enqueueToolInvalidation(c, previous, serverIds);
                }
                enqueueToolInvalidation(c, tool, serverIds);
                c.commit();
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:195", e);
                try {
                    c.rollback();
                } catch (SQLException rollback) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:200",
                            rollback);
                    e.addSuppressed(rollback);
                }
                throw e;
            } finally {
                if (originalAutoCommit) {
                    try {
                        c.setAutoCommit(true);
                    } catch (SQLException ignored) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:211",
                                ignored);
                    }
                }
            }
        }
        return getTool(tool.id()).orElseThrow();
    }

    @Override
    public boolean supportsTransactionalBatchNotifications() {
        return true;
    }

    @Override
    public List<LocalToolRecord> writeToolsAtomically(List<LocalCatalogBatchStore.ToolWrite> writes) throws Exception {
        return writeToolsAtomicallyInternal(writes, false);
    }

    @Override
    public List<LocalToolRecord> writeToolsAtomicallyAndEnqueueNotifications(
            List<LocalCatalogBatchStore.ToolWrite> writes) throws Exception {
        return writeToolsAtomicallyInternal(writes, true);
    }

    private List<LocalToolRecord> writeToolsAtomicallyInternal(
            List<LocalCatalogBatchStore.ToolWrite> writes, boolean enqueueNotifications) throws Exception {
        if (writes == null || writes.isEmpty()) return List.of();
        try (Connection c = dataSource.getConnection()) {
            boolean originalAutoCommit = c.getAutoCommit();
            try {
                if (originalAutoCommit) c.setAutoCommit(false);
                ArrayList<LocalToolRecord> previous = new ArrayList<>(writes.size());
                for (LocalCatalogBatchStore.ToolWrite write : writes) {
                    if (write.create()) {
                        previous.add(null);
                        insertTool(c, write.value());
                    } else {
                        LocalToolRecord before =
                                enqueueNotifications ? lockTool(c, write.value().id()) : null;
                        if (before != null && before.version() != write.expectedVersion()) {
                            throw versionConflict("tool", write.value().id(), write.expectedVersion());
                        }
                        previous.add(before);
                        updateTool(c, write.value(), write.expectedVersion());
                    }
                }
                ArrayList<LocalToolRecord> committed = new ArrayList<>(writes.size());
                for (LocalCatalogBatchStore.ToolWrite write : writes) {
                    committed.add(toolById(c, write.value().id())
                            .orElseThrow(() -> new IllegalStateException("Tool disappeared inside atomic write: "
                                    + write.value().id())));
                }
                if (enqueueNotifications) {
                    for (int i = 0; i < writes.size(); i++) {
                        LocalCatalogBatchStore.ToolWrite write = writes.get(i);
                        LocalToolRecord after = committed.get(i);
                        Set<String> serverIds = associatedServerIds(c, "tool", after.id());
                        LocalToolRecord before = previous.get(i);
                        if (before != null && scopeChanged(before, after)) {
                            enqueueToolInvalidation(c, before, serverIds);
                        }
                        enqueueToolInvalidation(c, after, serverIds);
                    }
                }
                c.commit();
                return List.copyOf(committed);
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:280", e);
                try {
                    c.rollback();
                } catch (SQLException rollback) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:285",
                            rollback);
                    e.addSuppressed(rollback);
                }
                throw e;
            } finally {
                if (originalAutoCommit) {
                    try {
                        c.setAutoCommit(true);
                    } catch (SQLException ignored) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:296",
                                ignored);
                    }
                }
            }
        }
    }

    private void insertTool(Connection c, LocalToolRecord tool) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(INSERT_TOOL_SQL)) {
            int i = 1;
            ps.setString(i++, tool.id());
            i = bindToolMutable(ps, tool, i);
            ps.setLong(i++, tool.createdAt());
            ps.setLong(i++, tool.updatedAt());
            ps.setLong(i, tool.version());
            ps.executeUpdate();
        }
    }

    private void updateTool(Connection c, LocalToolRecord tool, long expectedVersion) throws Exception {
        ScopeVersion current = lockScopeVersion(c, "clever_local_tool", tool.id());
        requireExpectedVersion("tool", tool.id(), expectedVersion, current);
        validateAssociationScopeMutation(
                c, "tool", "Tool", tool.id(), current, tool.visibility(), tool.teamId(), tool.ownerId());
        try (PreparedStatement ps = c.prepareStatement(UPDATE_TOOL_SQL)) {
            int i = bindToolMutable(ps, tool, 1);
            ps.setLong(i++, tool.updatedAt());
            ps.setString(i++, tool.id());
            ps.setLong(i, expectedVersion);
            if (ps.executeUpdate() != 1) throw versionConflict("tool", tool.id(), expectedVersion);
        }
    }

    private Optional<LocalToolRecord> toolById(Connection c, String id) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("SELECT * FROM clever_local_tool WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(readTool(rs)) : Optional.empty();
            }
        }
    }

    @Override
    public boolean deleteTool(String id) throws Exception {
        return deleteUnreferenced("clever_local_tool", "tool", "Tool", id, null);
    }

    @Override
    public boolean deleteToolIfVersion(String id, long expectedVersion) throws Exception {
        return deleteUnreferenced("clever_local_tool", "tool", "Tool", id, expectedVersion);
    }

    @Override
    public boolean deleteToolIfVersionAndEnqueueNotification(LocalToolRecord tool) throws Exception {
        try (Connection c = dataSource.getConnection()) {
            boolean originalAutoCommit = c.getAutoCommit();
            try {
                if (originalAutoCommit) c.setAutoCommit(false);
                LocalToolRecord current = lockTool(c, tool.id());
                if (current == null || current.version() != tool.version()) {
                    c.rollback();
                    return false;
                }
                if (hasServerAssociation(c, "tool", tool.id())) {
                    throw new IllegalStateException("Tool is associated with a Virtual Server");
                }
                try (PreparedStatement ps =
                        c.prepareStatement("DELETE FROM clever_local_tool WHERE id=? AND version=?")) {
                    ps.setString(1, tool.id());
                    ps.setLong(2, tool.version());
                    if (ps.executeUpdate() != 1) {
                        c.rollback();
                        return false;
                    }
                }
                enqueueToolInvalidation(c, current, Set.of());
                c.commit();
                return true;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:377", e);
                try {
                    c.rollback();
                } catch (SQLException rollback) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:382",
                            rollback);
                    e.addSuppressed(rollback);
                }
                throw e;
            } finally {
                if (originalAutoCommit) {
                    try {
                        c.setAutoCommit(true);
                    } catch (SQLException ignored) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:393",
                                ignored);
                    }
                }
            }
        }
    }

    @Override
    public List<LocalResourceRecord> listResources(boolean includeInactive) throws Exception {
        String sql = "SELECT * FROM clever_local_resource" + (includeInactive ? "" : " WHERE enabled=TRUE")
                + " ORDER BY uri_hash,id";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            ArrayList<LocalResourceRecord> result = new ArrayList<>();
            while (rs.next()) result.add(readResource(rs));
            return List.copyOf(result);
        }
    }

    @Override
    public Optional<LocalResourceRecord> getResource(String id) throws Exception {
        return oneResource("SELECT * FROM clever_local_resource WHERE id=?", id, null);
    }

    @Override
    public Optional<LocalResourceRecord> findResourceByUri(String uri) throws Exception {
        return oneResource("SELECT * FROM clever_local_resource WHERE uri_hash=?", StableKeyHash.sha256(uri), uri);
    }

    @Override
    public boolean supportsTransactionalResourceNotifications() {
        return true;
    }

    @Override
    public LocalResourceRecord createResource(LocalResourceRecord resource) throws Exception {
        String sql =
                """
                INSERT INTO clever_local_resource
                (id,uri,uri_hash,name,description,mime_type,content,extension_metadata_json,tags_json,enabled,visibility,team_id,owner_id,
                 created_at,updated_at,version) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """;
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            bindResource(ps, resource, 1);
            ps.executeUpdate();
        }
        return getResource(resource.id()).orElseThrow();
    }

    @Override
    public LocalResourceRecord createResourceAndEnqueueNotification(LocalResourceRecord resource) throws Exception {
        String sql =
                """
                INSERT INTO clever_local_resource
                (id,uri,uri_hash,name,description,mime_type,content,extension_metadata_json,tags_json,enabled,visibility,team_id,owner_id,
                 created_at,updated_at,version) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """;
        try (Connection c = dataSource.getConnection()) {
            boolean originalAutoCommit = c.getAutoCommit();
            try {
                if (originalAutoCommit) c.setAutoCommit(false);
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    bindResource(ps, resource, 1);
                    ps.executeUpdate();
                }
                enqueueResourceInvalidation(c, resource, associatedServerIds(c, "resource", resource.id()));
                c.commit();
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:465", e);
                try {
                    c.rollback();
                } catch (SQLException rollback) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:470",
                            rollback);
                    e.addSuppressed(rollback);
                }
                throw e;
            } finally {
                if (originalAutoCommit) {
                    try {
                        c.setAutoCommit(true);
                    } catch (SQLException ignored) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:481",
                                ignored);
                    }
                }
            }
        }
        return getResource(resource.id()).orElseThrow();
    }

    @Override
    public LocalResourceRecord updateResource(LocalResourceRecord resource, long expectedVersion) throws Exception {
        return updateResourceInternal(resource, expectedVersion, false);
    }

    @Override
    public LocalResourceRecord updateResourceAndEnqueueNotification(LocalResourceRecord resource, long expectedVersion)
            throws Exception {
        return updateResourceInternal(resource, expectedVersion, true);
    }

    private LocalResourceRecord updateResourceInternal(
            LocalResourceRecord resource, long expectedVersion, boolean enqueueNotification) throws Exception {
        String sql =
                """
                UPDATE clever_local_resource SET uri=?,uri_hash=?,name=?,description=?,mime_type=?,content=?,extension_metadata_json=?,tags_json=?,
                enabled=?,visibility=?,team_id=?,owner_id=?,updated_at=?,version=version+1 WHERE id=? AND version=?
                """;
        try (Connection c = dataSource.getConnection()) {
            boolean originalAutoCommit = c.getAutoCommit();
            try {
                if (originalAutoCommit) c.setAutoCommit(false);
                LocalResourceRecord previous = enqueueNotification ? lockResource(c, resource.id()) : null;
                ScopeVersion current = previous == null
                        ? lockScopeVersion(c, "clever_local_resource", resource.id())
                        : new ScopeVersion(
                                previous.version(), previous.visibility(), previous.teamId(), previous.ownerId());
                requireExpectedVersion("resource", resource.id(), expectedVersion, current);
                validateAssociationScopeMutation(
                        c,
                        "resource",
                        "Resource",
                        resource.id(),
                        current,
                        resource.visibility(),
                        resource.teamId(),
                        resource.ownerId());
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    int i = 1;
                    ps.setString(i++, resource.uri());
                    ps.setString(i++, StableKeyHash.sha256(resource.uri()));
                    ps.setString(i++, resource.name());
                    ps.setString(i++, resource.description());
                    ps.setString(i++, resource.mimeType());
                    ps.setString(i++, resource.content());
                    ps.setString(i++, json(resource.extensionMetadata()));
                    ps.setString(i++, resource.tags() == null ? "[]" : json(resource.tags()));
                    ps.setBoolean(i++, resource.enabled());
                    ps.setString(i++, resource.visibility().wireValue());
                    ps.setString(i++, resource.teamId());
                    ps.setString(i++, resource.ownerId());
                    ps.setLong(i++, resource.updatedAt());
                    ps.setString(i++, resource.id());
                    ps.setLong(i, expectedVersion);
                    if (ps.executeUpdate() != 1) throw versionConflict("resource", resource.id(), expectedVersion);
                }
                if (enqueueNotification) {
                    Set<String> serverIds = associatedServerIds(c, "resource", resource.id());
                    if (scopeChanged(previous, resource)) enqueueResourceInvalidation(c, previous, serverIds);
                    enqueueResourceInvalidation(c, resource, serverIds);
                }
                c.commit();
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:554", e);
                try {
                    c.rollback();
                } catch (SQLException rollback) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:559",
                            rollback);
                    e.addSuppressed(rollback);
                }
                throw e;
            } finally {
                if (originalAutoCommit) {
                    try {
                        c.setAutoCommit(true);
                    } catch (SQLException ignored) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:570",
                                ignored);
                    }
                }
            }
        }
        return getResource(resource.id()).orElseThrow();
    }

    @Override
    public boolean deleteResource(String id) throws Exception {
        return deleteUnreferenced("clever_local_resource", "resource", "Resource", id, null);
    }

    @Override
    public boolean deleteResourceIfVersion(String id, long expectedVersion) throws Exception {
        return deleteUnreferenced("clever_local_resource", "resource", "Resource", id, expectedVersion);
    }

    @Override
    public boolean deleteResourceIfVersionAndEnqueueNotification(LocalResourceRecord resource) throws Exception {
        try (Connection c = dataSource.getConnection()) {
            boolean originalAutoCommit = c.getAutoCommit();
            try {
                if (originalAutoCommit) c.setAutoCommit(false);
                LocalResourceRecord current = lockResource(c, resource.id());
                if (current == null || current.version() != resource.version()) {
                    c.rollback();
                    return false;
                }
                if (hasServerAssociation(c, "resource", resource.id())) {
                    throw new IllegalStateException("Resource is associated with a Virtual Server");
                }
                try (PreparedStatement ps =
                        c.prepareStatement("DELETE FROM clever_local_resource WHERE id=? AND version=?")) {
                    ps.setString(1, resource.id());
                    ps.setLong(2, resource.version());
                    if (ps.executeUpdate() != 1) {
                        c.rollback();
                        return false;
                    }
                }
                enqueueResourceInvalidation(c, current, Set.of());
                c.commit();
                return true;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:617", e);
                try {
                    c.rollback();
                } catch (SQLException rollback) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:622",
                            rollback);
                    e.addSuppressed(rollback);
                }
                throw e;
            } finally {
                if (originalAutoCommit) {
                    try {
                        c.setAutoCommit(true);
                    } catch (SQLException ignored) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:633",
                                ignored);
                    }
                }
            }
        }
    }

    @Override
    public List<LocalPromptRecord> listPrompts(boolean includeInactive) throws Exception {
        String sql = "SELECT * FROM clever_local_prompt" + (includeInactive ? "" : " WHERE enabled=TRUE")
                + " ORDER BY name,id";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            ArrayList<LocalPromptRecord> result = new ArrayList<>();
            while (rs.next()) result.add(readPrompt(rs));
            return List.copyOf(result);
        }
    }

    @Override
    public Optional<LocalPromptRecord> getPrompt(String id) throws Exception {
        return onePrompt("SELECT * FROM clever_local_prompt WHERE id=?", id, null);
    }

    @Override
    public Optional<LocalPromptRecord> findPromptByName(String name) throws Exception {
        return onePrompt("SELECT * FROM clever_local_prompt WHERE name_hash=?", StableKeyHash.sha256(name), name);
    }

    @Override
    public boolean supportsTransactionalPromptNotifications() {
        return true;
    }

    @Override
    public LocalPromptRecord createPrompt(LocalPromptRecord prompt) throws Exception {
        String sql =
                """
                INSERT INTO clever_local_prompt
                (id,name,name_hash,display_name,description,template,arguments_json,tags_json,enabled,visibility,
                 team_id,owner_id,created_at,updated_at,version) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """;
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            bindPrompt(ps, prompt, 1);
            ps.executeUpdate();
        }
        return getPrompt(prompt.id()).orElseThrow();
    }

    @Override
    public LocalPromptRecord createPromptAndEnqueueNotification(LocalPromptRecord prompt) throws Exception {
        String sql =
                """
                INSERT INTO clever_local_prompt
                (id,name,name_hash,display_name,description,template,arguments_json,tags_json,enabled,visibility,
                 team_id,owner_id,created_at,updated_at,version) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """;
        try (Connection c = dataSource.getConnection()) {
            boolean originalAutoCommit = c.getAutoCommit();
            try {
                if (originalAutoCommit) c.setAutoCommit(false);
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    bindPrompt(ps, prompt, 1);
                    ps.executeUpdate();
                }
                enqueuePromptInvalidation(c, prompt, associatedServerIds(c, "prompt", prompt.id()));
                c.commit();
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:705", e);
                try {
                    c.rollback();
                } catch (SQLException rollback) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:710",
                            rollback);
                    e.addSuppressed(rollback);
                }
                throw e;
            } finally {
                if (originalAutoCommit) {
                    try {
                        c.setAutoCommit(true);
                    } catch (SQLException ignored) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:721",
                                ignored);
                    }
                }
            }
        }
        return getPrompt(prompt.id()).orElseThrow();
    }

    @Override
    public LocalPromptRecord updatePrompt(LocalPromptRecord prompt, long expectedVersion) throws Exception {
        return updatePromptInternal(prompt, expectedVersion, false);
    }

    @Override
    public LocalPromptRecord updatePromptAndEnqueueNotification(LocalPromptRecord prompt, long expectedVersion)
            throws Exception {
        return updatePromptInternal(prompt, expectedVersion, true);
    }

    private LocalPromptRecord updatePromptInternal(
            LocalPromptRecord prompt, long expectedVersion, boolean enqueueNotification) throws Exception {
        String sql =
                """
                UPDATE clever_local_prompt SET name=?,name_hash=?,display_name=?,description=?,template=?,arguments_json=?,
                tags_json=?,enabled=?,visibility=?,team_id=?,owner_id=?,updated_at=?,version=version+1 WHERE id=? AND version=?
                """;
        try (Connection c = dataSource.getConnection()) {
            boolean originalAutoCommit = c.getAutoCommit();
            try {
                if (originalAutoCommit) c.setAutoCommit(false);
                LocalPromptRecord previous = enqueueNotification ? lockPrompt(c, prompt.id()) : null;
                ScopeVersion current = previous == null
                        ? lockScopeVersion(c, "clever_local_prompt", prompt.id())
                        : new ScopeVersion(
                                previous.version(), previous.visibility(), previous.teamId(), previous.ownerId());
                requireExpectedVersion("prompt", prompt.id(), expectedVersion, current);
                validateAssociationScopeMutation(
                        c,
                        "prompt",
                        "Prompt",
                        prompt.id(),
                        current,
                        prompt.visibility(),
                        prompt.teamId(),
                        prompt.ownerId());
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    int i = 1;
                    ps.setString(i++, prompt.name());
                    ps.setString(i++, StableKeyHash.sha256(prompt.name()));
                    ps.setString(i++, prompt.displayName());
                    ps.setString(i++, prompt.description());
                    ps.setString(i++, prompt.template());
                    ps.setString(i++, prompt.arguments() == null ? "[]" : json(prompt.arguments()));
                    ps.setString(i++, prompt.tags() == null ? "[]" : json(prompt.tags()));
                    ps.setBoolean(i++, prompt.enabled());
                    ps.setString(i++, prompt.visibility().wireValue());
                    ps.setString(i++, prompt.teamId());
                    ps.setString(i++, prompt.ownerId());
                    ps.setLong(i++, prompt.updatedAt());
                    ps.setString(i++, prompt.id());
                    ps.setLong(i, expectedVersion);
                    if (ps.executeUpdate() != 1) throw versionConflict("prompt", prompt.id(), expectedVersion);
                }
                if (enqueueNotification) {
                    Set<String> serverIds = associatedServerIds(c, "prompt", prompt.id());
                    if (scopeChanged(previous, prompt)) enqueuePromptInvalidation(c, previous, serverIds);
                    enqueuePromptInvalidation(c, prompt, serverIds);
                }
                c.commit();
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:793", e);
                try {
                    c.rollback();
                } catch (SQLException rollback) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:798",
                            rollback);
                    e.addSuppressed(rollback);
                }
                throw e;
            } finally {
                if (originalAutoCommit) {
                    try {
                        c.setAutoCommit(true);
                    } catch (SQLException ignored) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:809",
                                ignored);
                    }
                }
            }
        }
        return getPrompt(prompt.id()).orElseThrow();
    }

    @Override
    public boolean deletePrompt(String id) throws Exception {
        return deleteUnreferenced("clever_local_prompt", "prompt", "Prompt", id, null);
    }

    @Override
    public boolean deletePromptIfVersion(String id, long expectedVersion) throws Exception {
        return deleteUnreferenced("clever_local_prompt", "prompt", "Prompt", id, expectedVersion);
    }

    @Override
    public boolean deletePromptIfVersionAndEnqueueNotification(LocalPromptRecord prompt) throws Exception {
        try (Connection c = dataSource.getConnection()) {
            boolean originalAutoCommit = c.getAutoCommit();
            try {
                if (originalAutoCommit) c.setAutoCommit(false);
                LocalPromptRecord current = lockPrompt(c, prompt.id());
                if (current == null || current.version() != prompt.version()) {
                    c.rollback();
                    return false;
                }
                if (hasServerAssociation(c, "prompt", prompt.id())) {
                    throw new IllegalStateException("Prompt is associated with a Virtual Server");
                }
                try (PreparedStatement ps =
                        c.prepareStatement("DELETE FROM clever_local_prompt WHERE id=? AND version=?")) {
                    ps.setString(1, prompt.id());
                    ps.setLong(2, prompt.version());
                    if (ps.executeUpdate() != 1) {
                        c.rollback();
                        return false;
                    }
                }
                enqueuePromptInvalidation(c, current, Set.of());
                c.commit();
                return true;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:856", e);
                try {
                    c.rollback();
                } catch (SQLException rollback) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:861",
                            rollback);
                    e.addSuppressed(rollback);
                }
                throw e;
            } finally {
                if (originalAutoCommit) {
                    try {
                        c.setAutoCommit(true);
                    } catch (SQLException ignored) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:872",
                                ignored);
                    }
                }
            }
        }
    }

    private static ScopeVersion lockScopeVersion(Connection c, String table, String id) throws SQLException {
        // table is selected only from internal constants in this store.
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT version,visibility,team_id,owner_id FROM " + table + " WHERE id=? FOR UPDATE")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new ScopeVersion(
                        rs.getLong("version"),
                        Visibility.parse(rs.getString("visibility")),
                        rs.getString("team_id"),
                        rs.getString("owner_id"));
            }
        }
    }

    private static void requireExpectedVersion(String type, String id, long expectedVersion, ScopeVersion current) {
        if (current == null || current.version() != expectedVersion) {
            throw versionConflict(type, id, expectedVersion);
        }
    }

    private static void validateAssociationScopeMutation(
            Connection c,
            String entityType,
            String displayType,
            String entityId,
            ScopeVersion current,
            Visibility targetVisibility,
            String targetTeamId,
            String targetOwnerId)
            throws Exception {
        if (current.visibility() == targetVisibility
                && Objects.equals(current.teamId(), targetTeamId)
                && Objects.equals(current.ownerId(), targetOwnerId)) {
            return;
        }

        try (PreparedStatement ps = c.prepareStatement(
                """
                SELECT s.id,s.visibility,s.team_id,s.owner_id
                FROM clever_server_entity e
                JOIN clever_server s ON s.id=e.server_id
                WHERE e.entity_type=? AND e.entity_id=?
                ORDER BY s.id
                """)) {
            ps.setString(1, entityType);
            ps.setString(2, entityId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String serverId = rs.getString("id");
                    Visibility serverVisibility = Visibility.parse(rs.getString("visibility"));
                    String serverTeamId = rs.getString("team_id");
                    String serverOwnerId = rs.getString("owner_id");
                    if (!audienceContainedAfterMutation(
                            c,
                            serverVisibility,
                            serverTeamId,
                            serverOwnerId,
                            targetVisibility,
                            targetTeamId,
                            targetOwnerId)) {
                        throw new IllegalStateException(displayType
                                + " scope mutation would invalidate Virtual Server association: " + serverId);
                    }
                }
            }
        }
    }

    private static boolean audienceContainedAfterMutation(
            Connection c,
            Visibility serverVisibility,
            String serverTeamId,
            String serverOwnerId,
            Visibility childVisibility,
            String childTeamId,
            String childOwnerId)
            throws Exception {
        return ServerAssociationPolicy.audienceContained(
                serverVisibility,
                serverTeamId,
                serverOwnerId,
                childVisibility,
                childTeamId,
                childOwnerId,
                (teamId, userId) -> lockTeamMembership(c, teamId, userId));
    }

    private static boolean lockTeamMembership(Connection c, String teamId, String userId) throws SQLException {
        try (PreparedStatement ps =
                c.prepareStatement("SELECT 1 FROM clever_team_member WHERE team_id=? AND user_id=? FOR UPDATE")) {
            ps.setString(1, teamId);
            ps.setString(2, userId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static boolean scopeChanged(LocalToolRecord before, LocalToolRecord after) {
        return before.visibility() != after.visibility()
                || !Objects.equals(before.teamId(), after.teamId())
                || !Objects.equals(before.ownerId(), after.ownerId());
    }

    private static boolean scopeChanged(LocalResourceRecord before, LocalResourceRecord after) {
        return before.visibility() != after.visibility()
                || !Objects.equals(before.teamId(), after.teamId())
                || !Objects.equals(before.ownerId(), after.ownerId());
    }

    private static boolean scopeChanged(LocalPromptRecord before, LocalPromptRecord after) {
        return before.visibility() != after.visibility()
                || !Objects.equals(before.teamId(), after.teamId())
                || !Objects.equals(before.ownerId(), after.ownerId());
    }

    private static LocalPromptRecord lockPrompt(Connection c, String id) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("SELECT * FROM clever_local_prompt WHERE id=? FOR UPDATE")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? readPrompt(rs) : null;
            }
        }
    }

    private static LocalResourceRecord lockResource(Connection c, String id) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("SELECT * FROM clever_local_resource WHERE id=? FOR UPDATE")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? readResource(rs) : null;
            }
        }
    }

    private LocalToolRecord lockTool(Connection c, String id) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("SELECT * FROM clever_local_tool WHERE id=? FOR UPDATE")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? readTool(rs) : null;
            }
        }
    }

    private static Set<String> associatedServerIds(Connection c, String entityType, String entityId)
            throws SQLException {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT server_id FROM clever_server_entity "
                + "WHERE entity_type=? AND entity_id=? ORDER BY server_id")) {
            ps.setString(1, entityType);
            ps.setString(2, entityId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) result.add(rs.getString(1));
            }
        }
        return Set.copyOf(result);
    }

    private void enqueueToolInvalidation(Connection c, LocalToolRecord tool, Set<String> serverIds) throws Exception {
        JdbcNotificationJournal.enqueueOutbox(
                c,
                secretCipher,
                new NotificationEventDraft(
                        NotificationEventType.TOOLS_LIST_CHANGED,
                        NotificationEventType.TOOLS_LIST_CHANGED.defaultPermission(),
                        tool.visibility(),
                        tool.teamId(),
                        tool.ownerId(),
                        null,
                        null,
                        tool.id(),
                        tool.name(),
                        serverIds,
                        null,
                        System.currentTimeMillis()));
    }

    private void enqueueResourceInvalidation(Connection c, LocalResourceRecord resource, Set<String> serverIds)
            throws Exception {
        JdbcNotificationJournal.enqueueOutbox(
                c,
                secretCipher,
                new NotificationEventDraft(
                        NotificationEventType.RESOURCES_LIST_CHANGED,
                        NotificationEventType.RESOURCES_LIST_CHANGED.defaultPermission(),
                        resource.visibility(),
                        resource.teamId(),
                        resource.ownerId(),
                        null,
                        null,
                        resource.id(),
                        resource.uri(),
                        serverIds,
                        null,
                        System.currentTimeMillis()));
    }

    private void enqueuePromptInvalidation(Connection c, LocalPromptRecord prompt, Set<String> serverIds)
            throws Exception {
        JdbcNotificationJournal.enqueueOutbox(
                c,
                secretCipher,
                new NotificationEventDraft(
                        NotificationEventType.PROMPTS_LIST_CHANGED,
                        NotificationEventType.PROMPTS_LIST_CHANGED.defaultPermission(),
                        prompt.visibility(),
                        prompt.teamId(),
                        prompt.ownerId(),
                        null,
                        null,
                        prompt.id(),
                        prompt.name(),
                        serverIds,
                        null,
                        System.currentTimeMillis()));
    }

    private record ScopeVersion(long version, Visibility visibility, String teamId, String ownerId) {}

    private Optional<LocalToolRecord> oneTool(String sql, String argument, String exactName) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, argument);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                LocalToolRecord record = readTool(rs);
                return exactName == null || exactName.equals(record.name()) ? Optional.of(record) : Optional.empty();
            }
        }
    }

    private Optional<LocalResourceRecord> oneResource(String sql, String argument, String exactUri) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, argument);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                LocalResourceRecord record = readResource(rs);
                return exactUri == null || exactUri.equals(record.uri()) ? Optional.of(record) : Optional.empty();
            }
        }
    }

    private Optional<LocalPromptRecord> onePrompt(String sql, String argument, String exactName) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, argument);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                LocalPromptRecord record = readPrompt(rs);
                return exactName == null || exactName.equals(record.name()) ? Optional.of(record) : Optional.empty();
            }
        }
    }

    private boolean deleteUnreferenced(
            String table, String entityType, String displayType, String id, Long expectedVersion) throws Exception {
        // table/entityType are internal constants selected by callers above, never user input.
        try (Connection c = dataSource.getConnection()) {
            boolean originalAutoCommit = c.getAutoCommit();
            try {
                if (originalAutoCommit) c.setAutoCommit(false);
                Long currentVersion = lockCurrentVersion(c, table, id);
                if (currentVersion == null
                        || (expectedVersion != null && currentVersion.longValue() != expectedVersion)) {
                    c.rollback();
                    return false;
                }
                if (hasServerAssociation(c, entityType, id)) {
                    throw new IllegalStateException(displayType + " is associated with a Virtual Server");
                }
                String sql = expectedVersion == null
                        ? "DELETE FROM " + table + " WHERE id=?"
                        : "DELETE FROM " + table + " WHERE id=? AND version=?";
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    ps.setString(1, id);
                    if (expectedVersion != null) ps.setLong(2, expectedVersion);
                    boolean deleted = ps.executeUpdate() == 1;
                    if (deleted) c.commit();
                    else c.rollback();
                    return deleted;
                }
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:1165", e);
                try {
                    c.rollback();
                } catch (SQLException rollback) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:1170",
                            rollback);
                    e.addSuppressed(rollback);
                }
                throw e;
            } finally {
                if (originalAutoCommit) {
                    try {
                        c.setAutoCommit(true);
                    } catch (SQLException ignored) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java:1181",
                                ignored);
                    }
                }
            }
        }
    }

    private static Long lockCurrentVersion(Connection c, String table, String id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT version FROM " + table + " WHERE id=? FOR UPDATE")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    private static boolean hasServerAssociation(Connection c, String entityType, String id) throws SQLException {
        try (PreparedStatement ps =
                c.prepareStatement("SELECT 1 FROM clever_server_entity WHERE entity_type=? AND entity_id=?")) {
            ps.setString(1, entityType);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private int bindToolMutable(PreparedStatement ps, LocalToolRecord tool, int i) throws Exception {
        ps.setString(i++, tool.name());
        ps.setString(i++, StableKeyHash.sha256(tool.name()));
        ps.setString(i++, tool.displayName());
        ps.setString(i++, tool.url());
        ps.setString(i++, tool.requestType());
        ps.setString(i++, tool.description());
        ps.setString(i++, encryptedJson(tool.headers()));
        ps.setString(i++, tool.inputSchema() == null ? "{}" : json(tool.inputSchema()));
        ps.setString(i++, json(tool.outputSchema()));
        ps.setString(i++, json(tool.annotations()));
        ps.setString(i++, json(tool.extensionMetadata()));
        ps.setString(i++, tool.jsonPathFilter());
        ps.setString(i++, tool.tags() == null ? "[]" : json(tool.tags()));
        ps.setString(i++, tool.authType());
        ps.setString(i++, encryptedJson(tool.authConfig()));
        if (tool.rateLimit() == null) ps.setNull(i++, java.sql.Types.INTEGER);
        else ps.setInt(i++, tool.rateLimit());
        if (tool.timeoutMs() == null) ps.setNull(i++, java.sql.Types.BIGINT);
        else ps.setLong(i++, tool.timeoutMs());
        ps.setString(i++, tool.baseUrl());
        ps.setString(i++, tool.pathTemplate());
        ps.setString(i++, json(tool.queryMapping()));
        ps.setString(i++, json(tool.headerMapping()));
        ps.setString(i++, json(tool.cookieMapping()));
        ps.setString(i++, tool.bodyMode());
        ps.setString(i++, tool.bodyArgument());
        ps.setString(i++, tool.bodyContentType());
        ps.setBoolean(i++, tool.exposePassthrough());
        ps.setString(i++, json(tool.allowlist()));
        ps.setString(i++, json(tool.pluginChainPre()));
        ps.setString(i++, json(tool.pluginChainPost()));
        ps.setBoolean(i++, tool.enabled());
        ps.setString(i++, tool.visibility().wireValue());
        ps.setString(i++, tool.teamId());
        ps.setString(i++, tool.ownerId());
        return i;
    }

    private void bindResource(PreparedStatement ps, LocalResourceRecord resource, int i) throws Exception {
        ps.setString(i++, resource.id());
        ps.setString(i++, resource.uri());
        ps.setString(i++, StableKeyHash.sha256(resource.uri()));
        ps.setString(i++, resource.name());
        ps.setString(i++, resource.description());
        ps.setString(i++, resource.mimeType());
        ps.setString(i++, resource.content());
        ps.setString(i++, json(resource.extensionMetadata()));
        ps.setString(i++, resource.tags() == null ? "[]" : json(resource.tags()));
        ps.setBoolean(i++, resource.enabled());
        ps.setString(i++, resource.visibility().wireValue());
        ps.setString(i++, resource.teamId());
        ps.setString(i++, resource.ownerId());
        ps.setLong(i++, resource.createdAt());
        ps.setLong(i++, resource.updatedAt());
        ps.setLong(i, resource.version());
    }

    private void bindPrompt(PreparedStatement ps, LocalPromptRecord prompt, int i) throws Exception {
        ps.setString(i++, prompt.id());
        ps.setString(i++, prompt.name());
        ps.setString(i++, StableKeyHash.sha256(prompt.name()));
        ps.setString(i++, prompt.displayName());
        ps.setString(i++, prompt.description());
        ps.setString(i++, prompt.template());
        ps.setString(i++, prompt.arguments() == null ? "[]" : json(prompt.arguments()));
        ps.setString(i++, prompt.tags() == null ? "[]" : json(prompt.tags()));
        ps.setBoolean(i++, prompt.enabled());
        ps.setString(i++, prompt.visibility().wireValue());
        ps.setString(i++, prompt.teamId());
        ps.setString(i++, prompt.ownerId());
        ps.setLong(i++, prompt.createdAt());
        ps.setLong(i++, prompt.updatedAt());
        ps.setLong(i, prompt.version());
    }

    LocalToolRecord readTool(ResultSet rs) throws Exception {
        return new LocalToolRecord(
                rs.getString("id"),
                rs.getString("name"),
                rs.getString("display_name"),
                rs.getString("url"),
                rs.getString("request_type"),
                rs.getString("description"),
                decryptedJson(rs.getString("headers_enc")),
                parseJson(rs.getString("input_schema")),
                parseJson(rs.getString("output_schema")),
                parseJson(rs.getString("annotations_json")),
                parseJson(rs.getString("extension_metadata_json")),
                rs.getString("jsonpath_filter"),
                parseJson(rs.getString("tags_json")),
                rs.getString("auth_type"),
                decryptedJson(rs.getString("auth_config_enc")),
                nullableInt(rs, "rate_limit"),
                nullableLong(rs, "timeout_ms"),
                rs.getString("base_url"),
                rs.getString("path_template"),
                parseJson(rs.getString("query_mapping_json")),
                parseJson(rs.getString("header_mapping_json")),
                parseJson(rs.getString("cookie_mapping_json")),
                rs.getString("body_mode"),
                rs.getString("body_argument"),
                rs.getString("body_content_type"),
                rs.getBoolean("expose_passthrough"),
                parseJson(rs.getString("allowlist_json")),
                parseJson(rs.getString("plugin_chain_pre_json")),
                parseJson(rs.getString("plugin_chain_post_json")),
                rs.getBoolean("enabled"),
                Visibility.parse(rs.getString("visibility")),
                rs.getString("team_id"),
                rs.getString("owner_id"),
                rs.getLong("created_at"),
                rs.getLong("updated_at"),
                rs.getLong("version"));
    }

    static LocalResourceRecord readResource(ResultSet rs) throws Exception {
        return new LocalResourceRecord(
                rs.getString("id"),
                rs.getString("uri"),
                rs.getString("name"),
                rs.getString("description"),
                rs.getString("mime_type"),
                rs.getString("content"),
                parseJson(rs.getString("extension_metadata_json")),
                parseJson(rs.getString("tags_json")),
                rs.getBoolean("enabled"),
                Visibility.parse(rs.getString("visibility")),
                rs.getString("team_id"),
                rs.getString("owner_id"),
                rs.getLong("created_at"),
                rs.getLong("updated_at"),
                rs.getLong("version"));
    }

    static LocalPromptRecord readPrompt(ResultSet rs) throws Exception {
        return new LocalPromptRecord(
                rs.getString("id"),
                rs.getString("name"),
                rs.getString("display_name"),
                rs.getString("description"),
                rs.getString("template"),
                parseJson(rs.getString("arguments_json")),
                parseJson(rs.getString("tags_json")),
                rs.getBoolean("enabled"),
                Visibility.parse(rs.getString("visibility")),
                rs.getString("team_id"),
                rs.getString("owner_id"),
                rs.getLong("created_at"),
                rs.getLong("updated_at"),
                rs.getLong("version"));
    }

    private static Integer nullableInt(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private String encryptedJson(JsonNode node) throws Exception {
        if (node == null || node.isNull() || node.isEmpty()) return null;
        return secretCipher.encrypt(JSON.writeValueAsString(node));
    }

    private JsonNode decryptedJson(String encrypted) throws Exception {
        return encrypted == null || encrypted.isBlank() ? null : parseJson(secretCipher.decrypt(encrypted));
    }

    private static String json(JsonNode node) throws Exception {
        return node == null || node.isNull() ? null : JSON.writeValueAsString(node);
    }

    private static JsonNode parseJson(String value) throws Exception {
        return value == null || value.isBlank() ? null : JSON.readTree(value);
    }

    private static IllegalStateException versionConflict(String type, String id, long expectedVersion) {
        return new IllegalStateException("Local " + type + " version conflict or missing entity: id=" + id
                + ", expectedVersion=" + expectedVersion);
    }
}
