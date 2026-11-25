package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.ManagementSessionFence;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.registry.OptimisticLockException;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.servers.ServerAssociationSnapshot;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import icu.funkye.clever.subscriptions.NotificationEventDraft;
import icu.funkye.clever.subscriptions.NotificationEventType;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

public final class JdbcServerStore implements ServerStore {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};
    private final DataSource dataSource;

    boolean usesDataSource(DataSource candidate) {
        return dataSource == candidate;
    }

    private final SecretCipher notificationSecretCipher;

    /**
     * Compatibility constructor for isolated stores/tests that do not install the core notification schema.
     * Production wiring supplies the shared SecretCipher and enables transactional outbox publication.
     */
    public JdbcServerStore(DataSource dataSource) {
        this(dataSource, null);
    }

    public JdbcServerStore(DataSource dataSource, SecretCipher notificationSecretCipher) {
        this.dataSource = dataSource;
        this.notificationSecretCipher = notificationSecretCipher;
    }

    /** Standard backend authority excludes caller-supplied or routing DataSources. */
    public boolean supportsAuthoritativeVersionedDelete() {
        return JdbcStorageBackend.isAuthoritativeTransactionDomain(dataSource);
    }

    /** Prove exact built-in JDBC stores use this identical DataSource object, never an advertised marker. */
    public boolean sharesDataSource(Object other) {
        if (!JdbcStorageBackend.isAuthoritativeTransactionDomain(dataSource)) return false;
        if (other instanceof JdbcIdentityStore identity) return identity.usesDataSource(dataSource);
        if (other instanceof JdbcSessionTokenStore sessions) return sessions.usesDataSource(dataSource);
        if (other instanceof JdbcA2AAgentStore agents) return agents.usesDataSource(dataSource);
        if (other instanceof JdbcGrpcServiceStore services) return services.usesDataSource(dataSource);
        if (other instanceof JdbcRegistryStore registry) return registry.usesDataSource(dataSource);
        if (other instanceof JdbcLocalCatalogStore catalog) return catalog.usesDataSource(dataSource);
        return false;
    }

    @Override
    public boolean supportsTransactionalNotificationOutbox() {
        return notificationSecretCipher != null;
    }

    @Override
    public List<ServerRecord> list() throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT s.*, i.incarnation FROM clever_server s LEFT JOIN clever_server_incarnation i ON i.server_id=s.id ORDER BY s.name,s.id");
                ResultSet rs = ps.executeQuery()) {
            List<ServerRecord> result = new ArrayList<>();
            while (rs.next()) result.add(read(c, rs));
            return List.copyOf(result);
        }
    }

    @Override
    public Optional<ServerRecord> get(String id) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT s.*, i.incarnation FROM clever_server s LEFT JOIN clever_server_incarnation i ON i.server_id=s.id WHERE s.id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(read(c, rs)) : Optional.empty();
            }
        }
    }

    @Override
    public ServerRecord create(ServerRecord server) throws Exception {
        return createInternal(server, List.of());
    }

    @Override
    public ServerRecord create(ServerRecord server, List<ServerAssociationSnapshot> associationSnapshots)
            throws Exception {
        return createInternal(server, associationSnapshots);
    }

    private ServerRecord createInternal(ServerRecord server, List<ServerAssociationSnapshot> associationSnapshots)
            throws Exception {
        String sql =
                """
                INSERT INTO clever_server
                (id,name,description,icon,tags_json,enabled,visibility,team_id,owner_id,created_at,updated_at,version)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """;
        try (Connection c = dataSource.getConnection()) {
            boolean ac = c.getAutoCommit();
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                bindCreate(ps, server);
                ps.executeUpdate();
                try (PreparedStatement marker = c.prepareStatement(
                        "INSERT INTO clever_server_incarnation(server_id,incarnation) VALUES (?,?)")) {
                    marker.setString(1, server.id());
                    marker.setString(2, java.util.UUID.randomUUID().toString());
                    marker.executeUpdate();
                }
                lockCatalogAssociations(c, server, associationSnapshots);
                replaceAssociations(c, server);
                c.commit();
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcServerStore.java:136", e);
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(ac);
            }
        }
        return get(server.id()).orElseThrow();
    }

    @Override
    public ServerRecord update(ServerRecord server) throws Exception {
        return updateInternal(server, List.of());
    }

    @Override
    public ServerRecord update(ServerRecord server, List<ServerAssociationSnapshot> associationSnapshots)
            throws Exception {
        return updateInternal(server, associationSnapshots);
    }

    @Override
    public long changeAssociation(
            ServerRecord expected, ServerAssociationSnapshot target, boolean add, ManagementSessionFence session)
            throws Exception {
        if (notificationSecretCipher == null || !JdbcStorageBackend.isAuthoritativeTransactionDomain(dataSource))
            throw new UnsupportedOperationException("Transactional association authority unavailable");
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(session, "session");
        try (Connection c = dataSource.getConnection()) {
            boolean ac = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                lockAdministratorSession(c, session);
                ServerRecord before = lockServer(c, expected.id());
                if (before == null
                        || before.version() != expected.version()
                        || before.enabled() != expected.enabled()
                        || before.visibility() != expected.visibility()
                        || !Objects.equals(before.teamId(), expected.teamId())
                        || !Objects.equals(before.ownerId(), expected.ownerId()))
                    throw new OptimisticLockException("Server changed before association update");
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT incarnation FROM clever_server_incarnation WHERE server_id=? FOR UPDATE")) {
                    ps.setString(1, expected.id());
                    try (ResultSet rs = ps.executeQuery()) {
                        if (expected.incarnation() == null
                                || !rs.next()
                                || !expected.incarnation().equals(rs.getString(1)))
                            throw new OptimisticLockException("Server identity changed before association update");
                    }
                }
                lockFederatedGateways(c, List.of(target));
                lockAuthorizationSnapshot(c, target);
                if (add) lockRequiredTeamMemberships(c, before, List.of(target));
                requireUnexpiredSession(session);
                String type =
                        switch (target.entityType()) {
                            case TOOL -> "tool";
                            case RESOURCE -> "resource";
                            case PROMPT -> "prompt";
                            case A2A -> "a2a";
                            case GRPC -> "grpc";
                        };
                boolean exists =
                        switch (target.entityType()) {
                            case TOOL -> before.toolIds().contains(target.entityId());
                            case RESOURCE -> before.resourceIds().contains(target.entityId());
                            case PROMPT -> before.promptIds().contains(target.entityId());
                            case A2A -> before.a2aAgentIds().contains(target.entityId());
                            case GRPC -> before.grpcServiceIds().contains(target.entityId());
                        };
                if (exists == add) throw new OptimisticLockException("Association already changed");
                String sql = add
                        ? "INSERT INTO clever_server_entity(server_id,entity_type,entity_id) VALUES (?,?,?)"
                        : "DELETE FROM clever_server_entity WHERE server_id=? AND entity_type=? AND entity_id=?";
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    ps.setString(1, before.id());
                    ps.setString(2, type);
                    ps.setString(3, target.entityId());
                    if (ps.executeUpdate() != 1) throw new OptimisticLockException("Association changed");
                }
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE clever_server SET updated_at=?,version=version+1 WHERE id=? AND version=?")) {
                    ps.setLong(1, System.currentTimeMillis());
                    ps.setString(2, before.id());
                    ps.setLong(3, before.version());
                    if (ps.executeUpdate() != 1)
                        throw new OptimisticLockException("Server changed before association update");
                }
                ServerRecord after = lockServer(c, before.id());
                enqueueServerInvalidations(c, before, after);
                requireUnexpiredSession(session);
                c.commit();
                return after.version();
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcServerStore.java:234", e);
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(ac);
            }
        }
    }

    private static void requireUnexpiredSession(ManagementSessionFence session) throws OptimisticLockException {
        if (session.expiresAt() <= java.time.Instant.now().getEpochSecond())
            throw new OptimisticLockException("Administrator session expired");
    }

    private static void lockAdministratorSession(Connection c, ManagementSessionFence session) throws Exception {
        try (PreparedStatement ps =
                c.prepareStatement("SELECT enabled,is_admin FROM clever_user WHERE id=? FOR UPDATE")) {
            ps.setString(1, session.userId());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next() || !rs.getBoolean("enabled") || !rs.getBoolean("is_admin"))
                    throw new OptimisticLockException("Administrator authorization changed");
            }
        }
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT user_id,issued_at,expires_at,revoked_at FROM clever_session_token WHERE jti=? FOR UPDATE")) {
            ps.setString(1, session.sessionId());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()
                        || !session.userId().equals(rs.getString("user_id"))
                        || session.issuedAt() != rs.getLong("issued_at")
                        || session.expiresAt() != rs.getLong("expires_at")
                        || rs.getLong("revoked_at") != 0
                        || session.expiresAt() <= java.time.Instant.now().getEpochSecond())
                    throw new OptimisticLockException("Administrator session changed or expired");
            }
        }
    }

    private ServerRecord updateInternal(ServerRecord server, List<ServerAssociationSnapshot> associationSnapshots)
            throws Exception {
        String sql =
                """
                UPDATE clever_server SET name=?,description=?,icon=?,tags_json=?,enabled=?,visibility=?,team_id=?,owner_id=?,
                  updated_at=?,version=version+1 WHERE id=? AND version=?
                """;
        try (Connection c = dataSource.getConnection()) {
            boolean ac = c.getAutoCommit();
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ServerRecord previous = lockServer(c, server.id());
                if (previous == null || previous.version() != server.version()) {
                    throw new OptimisticLockException(
                            "Server was modified concurrently or does not exist: " + server.id());
                }

                int i = 1;
                ps.setString(i++, server.name());
                nullable(ps, i++, server.description());
                nullable(ps, i++, server.icon());
                ps.setString(i++, JSON.writeValueAsString(server.tags()));
                ps.setBoolean(i++, server.enabled());
                ps.setString(i++, server.visibility().wireValue());
                nullable(ps, i++, server.teamId());
                nullable(ps, i++, server.ownerId());
                ps.setLong(i++, server.updatedAt());
                ps.setString(i++, server.id());
                ps.setLong(i, server.version());
                if (ps.executeUpdate() != 1) {
                    throw new OptimisticLockException(
                            "Server was modified concurrently or does not exist: " + server.id());
                }
                lockCatalogAssociations(c, server, associationSnapshots);
                replaceAssociations(c, server);
                if (notificationSecretCipher != null) enqueueServerInvalidations(c, previous, server);
                c.commit();
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcServerStore.java:311", e);
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(ac);
            }
        }
        return get(server.id()).orElseThrow();
    }

    @Override
    public boolean delete(String id) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("DELETE FROM clever_server WHERE id=?")) {
            ps.setString(1, id);
            try {
                return ps.executeUpdate() == 1;
            } catch (SQLException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcServerStore.java:330", e);
                if (isIntegrityConstraintViolation(e)) {
                    throw new OptimisticLockException("Server is still referenced and cannot be deleted");
                }
                throw e;
            }
        }
    }

    @Override
    public boolean deleteIfVersion(String id, long expectedVersion) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("DELETE FROM clever_server WHERE id=? AND version=?")) {
            ps.setString(1, id);
            ps.setLong(2, expectedVersion);
            try {
                return ps.executeUpdate() == 1;
            } catch (SQLException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcServerStore.java:349", e);
                if (isIntegrityConstraintViolation(e)) {
                    throw new OptimisticLockException("Server is still referenced and cannot be deleted");
                }
                throw e;
            }
        }
    }

    /** Atomically reject a stale view after deletion and recreation of the same id/version. */
    public boolean deleteIfVersionAndIncarnation(ServerRecord expected, String incarnation) throws Exception {
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try {
                boolean deleted = false;
                if (lockAndMatchScope(c, expected)) {
                    try (PreparedStatement ps = c.prepareStatement(
                            "DELETE FROM clever_server WHERE id=? AND version=? AND EXISTS (SELECT 1 FROM clever_server_incarnation i WHERE i.server_id=clever_server.id AND i.incarnation=?)")) {
                        ps.setString(1, expected.id());
                        ps.setLong(2, expected.version());
                        ps.setString(3, incarnation);
                        deleted = ps.executeUpdate() == 1;
                    }
                }
                c.commit();
                return deleted;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcServerStore.java:377", e);
                c.rollback();
                if (e instanceof SQLException sql && isIntegrityConstraintViolation(sql))
                    throw new OptimisticLockException("Server is still referenced and cannot be deleted");
                throw e;
            }
        }
    }

    /** Assign a missing marker without replacing a marker assigned by another instance. */
    public Optional<ServerRecord> repairMissingIncarnation(ServerRecord expected) throws Exception {
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try {
                if (lockAndMatchScope(c, expected)) {
                    try (PreparedStatement ps = c.prepareStatement(
                            "INSERT INTO clever_server_incarnation(server_id,incarnation) SELECT s.id,? FROM clever_server s WHERE s.id=? AND NOT EXISTS (SELECT 1 FROM clever_server_incarnation i WHERE i.server_id=s.id)")) {
                        ps.setString(1, java.util.UUID.randomUUID().toString());
                        ps.setString(2, expected.id());
                        ps.executeUpdate();
                    }
                }
                c.commit();
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcServerStore.java:402", e);
                c.rollback();
                throw e;
            }
        }
        return get(expected.id());
    }

    private static boolean lockAndMatchScope(Connection c, ServerRecord expected) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT id,version,visibility,team_id,owner_id FROM clever_server WHERE id=? FOR UPDATE")) {
            ps.setString(1, expected.id());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next()
                        && Objects.equals(rs.getString("id"), expected.id())
                        && rs.getLong("version") == expected.version()
                        && Objects.equals(
                                rs.getString("visibility"),
                                expected.visibility().wireValue())
                        && Objects.equals(rs.getString("team_id"), expected.teamId())
                        && Objects.equals(rs.getString("owner_id"), expected.ownerId());
            }
        }
    }

    private static boolean isIntegrityConstraintViolation(SQLException error) {
        for (SQLException current = error; current != null; current = current.getNextException()) {
            String state = current.getSQLState();
            if (state != null && state.startsWith("23")) return true;
        }
        return false;
    }

    private static void bindCreate(PreparedStatement ps, ServerRecord s) throws Exception {
        int i = 1;
        ps.setString(i++, s.id());
        ps.setString(i++, s.name());
        nullable(ps, i++, s.description());
        nullable(ps, i++, s.icon());
        ps.setString(i++, JSON.writeValueAsString(s.tags()));
        ps.setBoolean(i++, s.enabled());
        ps.setString(i++, s.visibility().wireValue());
        nullable(ps, i++, s.teamId());
        nullable(ps, i++, s.ownerId());
        ps.setLong(i++, s.createdAt());
        ps.setLong(i++, s.updatedAt());
        ps.setLong(i, s.version());
    }

    /**
     * Revalidate protocol-entity providers at the persistence boundary and hold their row locks until
     * the Server association transaction commits. When ServerRegistryService supplied authorization
     * snapshots, the locked rows must still be the exact provider/version/scope that passed policy checks.
     */
    private static void lockCatalogAssociations(
            Connection c, ServerRecord server, List<ServerAssociationSnapshot> snapshots) throws Exception {
        if (snapshots == null || snapshots.isEmpty()) {
            // Compatibility path for direct store callers. Service-managed mutations always provide snapshots.
            lockProviderEntities(c, "tool", server.toolIds(), "clever_tool", "clever_local_tool");
            lockProviderEntities(c, "resource", server.resourceIds(), "clever_resource", "clever_local_resource");
            lockProviderEntities(c, "prompt", server.promptIds(), "clever_prompt", "clever_local_prompt");
            lockSingleProviderEntities(c, "A2A agent", server.a2aAgentIds(), "clever_a2a_agent");
            lockSingleProviderEntities(c, "gRPC service", server.grpcServiceIds(), "clever_grpc_service");
            return;
        }

        validateSnapshotCoverage(server, snapshots);
        lockFederatedGateways(c, snapshots);
        List<ServerAssociationSnapshot> ordered = new ArrayList<>(snapshots);
        ordered.sort(java.util.Comparator.comparingInt(
                        (ServerAssociationSnapshot value) -> associationLockOrder(value.entityType()))
                .thenComparing(ServerAssociationSnapshot::entityId));
        for (ServerAssociationSnapshot snapshot : ordered) {
            lockAuthorizationSnapshot(c, snapshot);
        }
        lockRequiredTeamMemberships(c, server, ordered);
    }

    private static int associationLockOrder(ServerAssociationSnapshot.EntityType type) {
        return switch (type) {
            case TOOL -> 0;
            case RESOURCE -> 1;
            case PROMPT -> 2;
            case A2A -> 3;
            case GRPC -> 4;
        };
    }

    private static void validateSnapshotCoverage(ServerRecord server, List<ServerAssociationSnapshot> snapshots)
            throws OptimisticLockException {
        Set<String> expected = new HashSet<>();
        server.toolIds().forEach(id -> expected.add(snapshotKey(ServerAssociationSnapshot.EntityType.TOOL, id)));
        server.resourceIds()
                .forEach(id -> expected.add(snapshotKey(ServerAssociationSnapshot.EntityType.RESOURCE, id)));
        server.promptIds().forEach(id -> expected.add(snapshotKey(ServerAssociationSnapshot.EntityType.PROMPT, id)));
        server.a2aAgentIds().forEach(id -> expected.add(snapshotKey(ServerAssociationSnapshot.EntityType.A2A, id)));
        server.grpcServiceIds().forEach(id -> expected.add(snapshotKey(ServerAssociationSnapshot.EntityType.GRPC, id)));

        Set<String> actual = new HashSet<>();
        for (ServerAssociationSnapshot snapshot : snapshots) {
            if (!actual.add(snapshotKey(snapshot.entityType(), snapshot.entityId()))) {
                throw new OptimisticLockException(
                        "Duplicate Server association authorization snapshot: " + snapshot.entityId());
            }
        }
        if (!expected.equals(actual)) {
            throw new OptimisticLockException(
                    "Server association authorization snapshot coverage changed before persistence");
        }
    }

    private static String snapshotKey(ServerAssociationSnapshot.EntityType type, String id) {
        return type.name() + ":" + id;
    }

    private static void lockFederatedGateways(Connection c, List<ServerAssociationSnapshot> snapshots)
            throws Exception {
        Set<String> gatewayIds = new java.util.TreeSet<>();
        for (ServerAssociationSnapshot snapshot : snapshots) {
            if (snapshot.provider() == ServerAssociationSnapshot.Provider.FEDERATED && snapshot.gatewayId() != null) {
                gatewayIds.add(snapshot.gatewayId());
            }
        }
        for (String gatewayId : gatewayIds) {
            try (PreparedStatement ps =
                    c.prepareStatement("SELECT enabled FROM clever_gateway WHERE id=? FOR UPDATE")) {
                ps.setString(1, gatewayId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next() || !rs.getBoolean("enabled")) {
                        throw new OptimisticLockException(
                                "Associated federated gateway became unavailable before Server persistence: "
                                        + gatewayId);
                    }
                }
            }
        }
    }

    private static void lockAuthorizationSnapshot(Connection c, ServerAssociationSnapshot expected) throws Exception {
        switch (expected.entityType()) {
            case TOOL -> lockDualProviderSnapshot(c, expected, "tool", "clever_tool", "clever_local_tool");
            case RESOURCE ->
                lockDualProviderSnapshot(c, expected, "resource", "clever_resource", "clever_local_resource");
            case PROMPT -> lockDualProviderSnapshot(c, expected, "prompt", "clever_prompt", "clever_local_prompt");
            case A2A ->
                lockSingleProviderSnapshot(
                        c, expected, "A2A agent", "clever_a2a_agent", ServerAssociationSnapshot.Provider.A2A);
            case GRPC ->
                lockSingleProviderSnapshot(
                        c, expected, "gRPC service", "clever_grpc_service", ServerAssociationSnapshot.Provider.GRPC);
        }
    }

    private static void lockDualProviderSnapshot(
            Connection c, ServerAssociationSnapshot expected, String type, String federatedTable, String localTable)
            throws Exception {
        // Fixed table order prevents opposite-provider snapshots from acquiring row locks in different orders.
        LockedEntity federated = lockFederatedEntityRow(c, federatedTable, expected.entityId());
        LockedEntity local = lockEntityRow(c, localTable, expected.entityId());
        int providers = (federated == null ? 0 : 1) + (local == null ? 0 : 1);
        if (providers != 1) {
            throw new OptimisticLockException(
                    providers == 0
                            ? "Associated " + type + " disappeared before Server persistence: " + expected.entityId()
                            : "Associated " + type + " provider changed concurrently: " + expected.entityId());
        }

        ServerAssociationSnapshot.Provider actualProvider = federated != null
                ? ServerAssociationSnapshot.Provider.FEDERATED
                : ServerAssociationSnapshot.Provider.LOCAL;
        verifyAuthorizationSnapshot(expected, type, actualProvider, federated != null ? federated : local);
    }

    private static void lockSingleProviderSnapshot(
            Connection c,
            ServerAssociationSnapshot expected,
            String type,
            String table,
            ServerAssociationSnapshot.Provider provider)
            throws Exception {
        LockedEntity actual = lockEntityRow(c, table, expected.entityId());
        if (actual == null) {
            throw new OptimisticLockException(
                    "Associated " + type + " disappeared before Server persistence: " + expected.entityId());
        }
        verifyAuthorizationSnapshot(expected, type, provider, actual);
    }

    private static void verifyAuthorizationSnapshot(
            ServerAssociationSnapshot expected,
            String type,
            ServerAssociationSnapshot.Provider actualProvider,
            LockedEntity actual)
            throws OptimisticLockException {
        if (actualProvider != expected.provider()
                || !actual.enabled()
                || actual.version() != expected.version()
                || actual.visibility() != expected.visibility()
                || !Objects.equals(actual.teamId(), expected.teamId())
                || !Objects.equals(actual.ownerId(), expected.ownerId())
                || (actualProvider == ServerAssociationSnapshot.Provider.FEDERATED
                        && expected.gatewayId() != null
                        && !Objects.equals(actual.gatewayId(), expected.gatewayId()))) {
            throw new OptimisticLockException("Associated " + type
                    + " authorization snapshot changed before Server persistence: " + expected.entityId());
        }
    }

    private static void lockRequiredTeamMemberships(
            Connection c, ServerRecord server, List<ServerAssociationSnapshot> snapshots) throws Exception {
        if (server.visibility() != Visibility.PRIVATE) return;
        if (server.ownerId() == null || server.ownerId().isBlank()) {
            throw new OptimisticLockException(
                    "Private Server owner is missing before association persistence: " + server.id());
        }

        Set<String> requiredTeams = new java.util.TreeSet<>();
        for (ServerAssociationSnapshot snapshot : snapshots) {
            if (snapshot.visibility() == Visibility.TEAM) {
                if (snapshot.teamId() == null || snapshot.teamId().isBlank()) {
                    throw new OptimisticLockException(
                            "Associated team-scoped entity lost team_id before Server persistence: "
                                    + snapshot.entityId());
                }
                requiredTeams.add(snapshot.teamId());
            }
        }
        for (String teamId : requiredTeams) {
            if (!lockTeamMembership(c, teamId, server.ownerId())) {
                throw new OptimisticLockException(
                        "Private Server owner is no longer a member of associated child team: " + teamId);
            }
        }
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

    private static void lockProviderEntities(
            Connection c, String type, Set<String> ids, String federatedTable, String localTable) throws Exception {
        List<String> ordered = new ArrayList<>(ids);
        ordered.sort(String::compareTo);
        for (String id : ordered) {
            int providers = 0;
            if (lockFederatedEntityRow(c, federatedTable, id) != null) providers++;
            if (lockEntityRow(c, localTable, id) != null) providers++;
            if (providers != 1) {
                throw new OptimisticLockException(
                        providers == 0
                                ? "Associated " + type + " disappeared before Server persistence: " + id
                                : "Associated " + type + " provider changed concurrently: " + id);
            }
        }
    }

    private static void lockSingleProviderEntities(Connection c, String type, Set<String> ids, String table)
            throws Exception {
        List<String> ordered = new ArrayList<>(ids);
        ordered.sort(String::compareTo);
        for (String id : ordered) {
            if (lockEntityRow(c, table, id) == null) {
                throw new OptimisticLockException(
                        "Associated " + type + " disappeared before Server persistence: " + id);
            }
        }
    }

    private static LockedEntity lockFederatedEntityRow(Connection c, String table, String id) throws SQLException {
        // table is selected only from internal constants above.
        try (PreparedStatement ps =
                c.prepareStatement("SELECT gateway_id,enabled,version,visibility,team_id,owner_id FROM " + table
                        + " WHERE id=? FOR UPDATE")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new LockedEntity(
                        rs.getBoolean("enabled"),
                        rs.getLong("version"),
                        Visibility.parse(rs.getString("visibility")),
                        rs.getString("team_id"),
                        rs.getString("owner_id"),
                        rs.getString("gateway_id"));
            }
        }
    }

    private static LockedEntity lockEntityRow(Connection c, String table, String id) throws SQLException {
        // table is selected only from internal constants above.
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT enabled,version,visibility,team_id,owner_id FROM " + table + " WHERE id=? FOR UPDATE")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new LockedEntity(
                        rs.getBoolean("enabled"),
                        rs.getLong("version"),
                        Visibility.parse(rs.getString("visibility")),
                        rs.getString("team_id"),
                        rs.getString("owner_id"),
                        null);
            }
        }
    }

    private record LockedEntity(
            boolean enabled, long version, Visibility visibility, String teamId, String ownerId, String gatewayId) {}

    private static ServerRecord lockServer(Connection c, String id) throws Exception {
        String name;
        String description;
        String icon;
        List<String> tags;
        boolean enabled;
        Visibility visibility;
        String teamId;
        String ownerId;
        long createdAt;
        long updatedAt;
        long version;
        try (PreparedStatement ps = c.prepareStatement("SELECT * FROM clever_server WHERE id=? FOR UPDATE")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                name = rs.getString("name");
                description = rs.getString("description");
                icon = rs.getString("icon");
                tags = JSON.readValue(rs.getString("tags_json"), STRING_LIST);
                enabled = rs.getBoolean("enabled");
                visibility = Visibility.parse(rs.getString("visibility"));
                teamId = rs.getString("team_id");
                ownerId = rs.getString("owner_id");
                createdAt = rs.getLong("created_at");
                updatedAt = rs.getLong("updated_at");
                version = rs.getLong("version");
            }
        }
        return new ServerRecord(
                id,
                name,
                description,
                icon,
                tags,
                enabled,
                visibility,
                teamId,
                ownerId,
                associations(c, id, "tool"),
                associations(c, id, "resource"),
                associations(c, id, "prompt"),
                associations(c, id, "a2a"),
                associations(c, id, "grpc"),
                createdAt,
                updatedAt,
                version);
    }

    private void enqueueServerInvalidations(Connection c, ServerRecord before, ServerRecord after) throws Exception {
        boolean scopeChanged = before.enabled() != after.enabled()
                || before.visibility() != after.visibility()
                || !Objects.equals(before.teamId(), after.teamId())
                || !Objects.equals(before.ownerId(), after.ownerId());
        boolean toolsChanged = scopeChanged
                || !before.toolIds().equals(after.toolIds())
                || !before.a2aAgentIds().equals(after.a2aAgentIds())
                || !before.grpcServiceIds().equals(after.grpcServiceIds());
        boolean resourcesChanged = scopeChanged || !before.resourceIds().equals(after.resourceIds());
        boolean promptsChanged = scopeChanged || !before.promptIds().equals(after.promptIds());
        long now = System.currentTimeMillis();
        if (toolsChanged) enqueueServerInvalidation(c, NotificationEventType.TOOLS_LIST_CHANGED, after, now);
        if (resourcesChanged) enqueueServerInvalidation(c, NotificationEventType.RESOURCES_LIST_CHANGED, after, now);
        if (promptsChanged) enqueueServerInvalidation(c, NotificationEventType.PROMPTS_LIST_CHANGED, after, now);
    }

    private void enqueueServerInvalidation(Connection c, NotificationEventType type, ServerRecord server, long now)
            throws Exception {
        JdbcNotificationJournal.enqueueOutbox(
                c,
                notificationSecretCipher,
                new NotificationEventDraft(
                        type,
                        type.defaultPermission(),
                        server.visibility(),
                        server.teamId(),
                        server.ownerId(),
                        null,
                        null,
                        null,
                        null,
                        Set.of(server.id()),
                        null,
                        now));
    }

    private static void replaceAssociations(Connection c, ServerRecord server) throws Exception {
        try (PreparedStatement delete = c.prepareStatement("DELETE FROM clever_server_entity WHERE server_id=?")) {
            delete.setString(1, server.id());
            delete.executeUpdate();
        }
        try (PreparedStatement insert = c.prepareStatement(
                "INSERT INTO clever_server_entity(server_id,entity_type,entity_id) VALUES (?,?,?)")) {
            addAssociations(insert, server.id(), "tool", server.toolIds());
            addAssociations(insert, server.id(), "resource", server.resourceIds());
            addAssociations(insert, server.id(), "prompt", server.promptIds());
            addAssociations(insert, server.id(), "a2a", server.a2aAgentIds());
            addAssociations(insert, server.id(), "grpc", server.grpcServiceIds());
            insert.executeBatch();
        }
    }

    private static void addAssociations(PreparedStatement insert, String serverId, String type, Set<String> ids)
            throws Exception {
        for (String id : ids) {
            insert.setString(1, serverId);
            insert.setString(2, type);
            insert.setString(3, id);
            insert.addBatch();
        }
    }

    static ServerRecord read(Connection c, ResultSet rs) throws Exception {
        String id = rs.getString("id");
        return readFields(rs, id, type -> associations(c, id, type));
    }

    static ServerRecord readSnapshot(ResultSet rs, java.util.Map<String, Set<String>> associations) throws Exception {
        String id = rs.getString("id");
        return readFields(rs, id, type -> associations.getOrDefault(type, Set.of()));
    }

    private static ServerRecord readFields(ResultSet rs, String id, AssociationLookup associations) throws Exception {
        List<String> tags = JSON.readValue(rs.getString("tags_json"), STRING_LIST);
        return new ServerRecord(
                id,
                rs.getString("name"),
                rs.getString("description"),
                rs.getString("icon"),
                tags,
                rs.getBoolean("enabled"),
                Visibility.parse(rs.getString("visibility")),
                rs.getString("team_id"),
                rs.getString("owner_id"),
                associations.get("tool"),
                associations.get("resource"),
                associations.get("prompt"),
                associations.get("a2a"),
                associations.get("grpc"),
                rs.getLong("created_at"),
                rs.getLong("updated_at"),
                rs.getLong("version"),
                rs.getString("incarnation"));
    }

    @FunctionalInterface
    private interface AssociationLookup {
        Set<String> get(String type) throws Exception;
    }

    private static Set<String> associations(Connection c, String serverId, String type) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT entity_id FROM clever_server_entity WHERE server_id=? AND entity_type=? ORDER BY entity_id")) {
            ps.setString(1, serverId);
            ps.setString(2, type);
            try (ResultSet rs = ps.executeQuery()) {
                LinkedHashSet<String> result = new LinkedHashSet<>();
                while (rs.next()) result.add(rs.getString(1));
                return Set.copyOf(result);
            }
        }
    }

    private static void nullable(PreparedStatement ps, int index, String value) throws Exception {
        if (value == null) ps.setNull(index, Types.VARCHAR);
        else ps.setString(index, value);
    }
}
