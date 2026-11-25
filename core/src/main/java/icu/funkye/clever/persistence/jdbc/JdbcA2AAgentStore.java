package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.a2a.A2AAgentStore;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.subscriptions.NotificationEventDraft;
import icu.funkye.clever.subscriptions.NotificationEventType;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Portable JDBC A2A agent store; sensitive auth configuration is encrypted at rest. */
public final class JdbcA2AAgentStore implements A2AAgentStore {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};
    private final DataSource dataSource;
    private final SecretCipher cipher;

    public JdbcA2AAgentStore(DataSource dataSource, SecretCipher cipher) {
        this.dataSource = dataSource;
        this.cipher = cipher;
    }

    /** Standard backend authority excludes caller-supplied or routing DataSources. */
    public boolean supportsAuthoritativeVersionedDelete() {
        return JdbcStorageBackend.isAuthoritativeTransactionDomain(dataSource);
    }

    boolean usesDataSource(DataSource candidate) {
        return dataSource == candidate;
    }

    @Override
    public boolean supportsTransactionalNotifications() {
        return true;
    }

    @Override
    public List<A2AAgentRecord> list(boolean includeInactive) throws Exception {
        String sql =
                "SELECT * FROM clever_a2a_agent" + (includeInactive ? "" : " WHERE enabled=TRUE") + " ORDER BY name,id";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            ArrayList<A2AAgentRecord> out = new ArrayList<>();
            while (rs.next()) out.add(read(rs));
            return List.copyOf(out);
        }
    }

    @Override
    public Optional<A2AAgentRecord> get(String id) throws Exception {
        return one("SELECT * FROM clever_a2a_agent WHERE id=?", id, null);
    }

    @Override
    public Optional<A2AAgentRecord> findByName(String name) throws Exception {
        return one("SELECT * FROM clever_a2a_agent WHERE name_hash=?", StableKeyHash.sha256(name), name);
    }

    @Override
    public A2AAgentRecord create(A2AAgentRecord agent) throws Exception {
        try (Connection c = dataSource.getConnection()) {
            insertAgent(c, agent);
        }
        return get(agent.id()).orElseThrow();
    }

    @Override
    public A2AAgentRecord createAndEnqueueNotification(A2AAgentRecord agent) throws Exception {
        try (Connection c = dataSource.getConnection()) {
            boolean auto = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                insertAgent(c, agent);
                enqueueAgentInvalidation(c, agent, associatedServerIds(c, agent.id()));
                c.commit();
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcA2AAgentStore.java:94", e);
                try {
                    c.rollback();
                } catch (Exception rollback) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcA2AAgentStore.java:99",
                            rollback);
                    e.addSuppressed(rollback);
                }
                throw e;
            } finally {
                c.setAutoCommit(auto);
            }
        }
        return get(agent.id()).orElseThrow();
    }

    private void insertAgent(Connection c, A2AAgentRecord agent) throws Exception {
        String sql =
                """
                INSERT INTO clever_a2a_agent
                (id,name,name_hash,endpoint_url,agent_type,protocol_version,description,passthrough_headers_json,
                 auth_type,auth_config_enc,tags_json,timeout_ms,enabled,visibility,team_id,owner_id,created_at,updated_at,version)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, agent.id());
            int i = bindMutable(ps, agent, 2);
            ps.setLong(i++, agent.createdAt());
            ps.setLong(i++, agent.updatedAt());
            ps.setLong(i, agent.version());
            ps.executeUpdate();
        }
    }

    @Override
    public A2AAgentRecord update(A2AAgentRecord agent, long expectedVersion) throws Exception {
        return updateInternal(agent, expectedVersion, false);
    }

    @Override
    public A2AAgentRecord updateAndEnqueueNotification(A2AAgentRecord agent, long expectedVersion) throws Exception {
        return updateInternal(agent, expectedVersion, true);
    }

    private A2AAgentRecord updateInternal(A2AAgentRecord agent, long expectedVersion, boolean enqueueNotification)
            throws Exception {
        String sql =
                """
                UPDATE clever_a2a_agent SET name=?,name_hash=?,endpoint_url=?,agent_type=?,protocol_version=?,description=?,
                passthrough_headers_json=?,auth_type=?,auth_config_enc=?,tags_json=?,timeout_ms=?,enabled=?,visibility=?,
                team_id=?,owner_id=?,updated_at=?,version=version+1 WHERE id=? AND version=?
                """;
        try (Connection c = dataSource.getConnection()) {
            boolean auto = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                A2AAgentRecord previous = enqueueNotification ? lockAgent(c, agent.id()) : null;
                JdbcServerAssociationScopeGuard.ScopeVersion current = previous == null
                        ? JdbcServerAssociationScopeGuard.lockScopeVersion(c, "clever_a2a_agent", agent.id())
                        : new JdbcServerAssociationScopeGuard.ScopeVersion(
                                previous.version(), previous.visibility(), previous.teamId(), previous.ownerId());
                if (current == null || current.version() != expectedVersion) {
                    throw new IllegalStateException("A2A agent version conflict or missing entity: id=" + agent.id()
                            + ", expectedVersion=" + expectedVersion);
                }
                JdbcServerAssociationScopeGuard.validateScopeMutation(
                        c,
                        "a2a",
                        "A2A agent",
                        agent.id(),
                        current,
                        agent.visibility(),
                        agent.teamId(),
                        agent.ownerId());

                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    int i = bindMutable(ps, agent, 1);
                    ps.setLong(i++, agent.updatedAt());
                    ps.setString(i++, agent.id());
                    ps.setLong(i, expectedVersion);
                    if (ps.executeUpdate() != 1) {
                        throw new IllegalStateException("A2A agent version conflict or missing entity: id=" + agent.id()
                                + ", expectedVersion=" + expectedVersion);
                    }
                }
                if (enqueueNotification) {
                    Set<String> serverIds = associatedServerIds(c, agent.id());
                    if (scopeChanged(previous, agent)) enqueueAgentInvalidation(c, previous, serverIds);
                    enqueueAgentInvalidation(c, agent, serverIds);
                }
                c.commit();
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcA2AAgentStore.java:188", e);
                try {
                    c.rollback();
                } catch (Exception rollback) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcA2AAgentStore.java:193",
                            rollback);
                    e.addSuppressed(rollback);
                }
                throw e;
            } finally {
                c.setAutoCommit(auto);
            }
        }
        return get(agent.id()).orElseThrow();
    }

    @Override
    public boolean delete(String id) throws Exception {
        return deleteInternal(id, null, null);
    }

    @Override
    public boolean deleteIfVersion(String id, long expectedVersion) throws Exception {
        return deleteInternal(id, expectedVersion, null);
    }

    @Override
    public boolean deleteIfVersionAndEnqueueNotification(A2AAgentRecord agent) throws Exception {
        return deleteInternal(agent.id(), agent.version(), agent);
    }

    private boolean deleteInternal(String id, Long expectedVersion, A2AAgentRecord notificationAgent) throws Exception {
        try (Connection c = dataSource.getConnection()) {
            boolean auto = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                JdbcServerAssociationScopeGuard.ScopeVersion current =
                        JdbcServerAssociationScopeGuard.lockDeleteCandidate(
                                c, "clever_a2a_agent", "a2a", "A2A agent", id, expectedVersion);
                if (current == null) {
                    c.rollback();
                    return false;
                }
                String sql = expectedVersion == null
                        ? "DELETE FROM clever_a2a_agent WHERE id=?"
                        : "DELETE FROM clever_a2a_agent WHERE id=? AND version=?";
                int deleted;
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    ps.setString(1, id);
                    if (expectedVersion != null) ps.setLong(2, expectedVersion);
                    deleted = ps.executeUpdate();
                }
                if (deleted != 1) {
                    throw new IllegalStateException("A2A agent version conflict before delete: id=" + id
                            + (expectedVersion == null ? "" : ", expectedVersion=" + expectedVersion));
                }
                if (notificationAgent != null) {
                    enqueueAgentInvalidation(c, notificationAgent, Set.of());
                }
                c.commit();
                return true;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcA2AAgentStore.java:252", e);
                try {
                    c.rollback();
                } catch (Exception rollback) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcA2AAgentStore.java:257",
                            rollback);
                    e.addSuppressed(rollback);
                }
                throw e;
            } finally {
                c.setAutoCommit(auto);
            }
        }
    }

    private static boolean scopeChanged(A2AAgentRecord before, A2AAgentRecord after) {
        return before.visibility() != after.visibility()
                || !Objects.equals(before.teamId(), after.teamId())
                || !Objects.equals(before.ownerId(), after.ownerId());
    }

    private A2AAgentRecord lockAgent(Connection c, String id) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("SELECT * FROM clever_a2a_agent WHERE id=? FOR UPDATE")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? read(rs) : null;
            }
        }
    }

    private static Set<String> associatedServerIds(Connection c, String id) throws Exception {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT server_id FROM clever_server_entity "
                + "WHERE entity_type='a2a' AND entity_id=? ORDER BY server_id")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) result.add(rs.getString(1));
            }
        }
        return Set.copyOf(result);
    }

    private void enqueueAgentInvalidation(Connection c, A2AAgentRecord agent, Set<String> serverIds) throws Exception {
        JdbcNotificationJournal.enqueueOutbox(
                c,
                cipher,
                new NotificationEventDraft(
                        NotificationEventType.TOOLS_LIST_CHANGED,
                        NotificationEventType.TOOLS_LIST_CHANGED.defaultPermission(),
                        agent.visibility(),
                        agent.teamId(),
                        agent.ownerId(),
                        null,
                        null,
                        agent.id(),
                        agent.name(),
                        serverIds,
                        null,
                        System.currentTimeMillis()));
    }

    private Optional<A2AAgentRecord> one(String sql, String value, String exactName) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, value);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                A2AAgentRecord record = read(rs);
                return exactName == null || exactName.equals(record.name()) ? Optional.of(record) : Optional.empty();
            }
        }
    }

    private int bindMutable(PreparedStatement ps, A2AAgentRecord a, int i) throws Exception {
        ps.setString(i++, a.name());
        ps.setString(i++, StableKeyHash.sha256(a.name()));
        ps.setString(i++, a.endpointUrl());
        ps.setString(i++, a.agentType());
        ps.setString(i++, a.protocolVersion());
        ps.setString(i++, a.description());
        ps.setString(i++, JSON.writeValueAsString(a.passthroughHeaders()));
        ps.setString(i++, a.authType());
        ps.setString(i++, encryptJson(a.authConfig()));
        ps.setString(i++, JSON.writeValueAsString(a.tags()));
        if (a.timeoutMs() == null) ps.setNull(i++, java.sql.Types.BIGINT);
        else ps.setLong(i++, a.timeoutMs());
        ps.setBoolean(i++, a.enabled());
        ps.setString(i++, a.visibility().wireValue());
        ps.setString(i++, a.teamId());
        ps.setString(i++, a.ownerId());
        return i;
    }

    A2AAgentRecord read(ResultSet rs) throws Exception {
        long timeout = rs.getLong("timeout_ms");
        Long timeoutMs = rs.wasNull() ? null : timeout;
        return new A2AAgentRecord(
                rs.getString("id"),
                rs.getString("name"),
                rs.getString("endpoint_url"),
                rs.getString("agent_type"),
                rs.getString("protocol_version"),
                rs.getString("description"),
                JSON.readValue(rs.getString("passthrough_headers_json"), STRING_LIST),
                rs.getString("auth_type"),
                decryptJson(rs.getString("auth_config_enc")),
                JSON.readValue(rs.getString("tags_json"), STRING_LIST),
                timeoutMs,
                rs.getBoolean("enabled"),
                Visibility.parse(rs.getString("visibility")),
                rs.getString("team_id"),
                rs.getString("owner_id"),
                rs.getLong("created_at"),
                rs.getLong("updated_at"),
                rs.getLong("version"));
    }

    private String encryptJson(JsonNode value) throws Exception {
        return value == null || value.isNull() || value.isEmpty()
                ? null
                : cipher.encrypt(JSON.writeValueAsString(value));
    }

    private JsonNode decryptJson(String value) throws Exception {
        return value == null || value.isBlank() ? null : JSON.readTree(cipher.decrypt(value));
    }
}
