package icu.funkye.clever.persistence;

import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.persistence.jdbc.JdbcA2AAgentStore;
import icu.funkye.clever.persistence.jdbc.JdbcGrpcServiceStore;
import icu.funkye.clever.persistence.jdbc.JdbcServerStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.servers.ServerRecord;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcA2AGrpcAssociationScopeTest {
    @Test
    void publicServerPreventsA2AAndGrpcFromNarrowingScope() throws Exception {
        DataSource ds = dataSource("a2a_grpc_scope_public");
        JdbcA2AAgentStore a2aStore = new JdbcA2AAgentStore(ds, SecretCipher.fromBase64(Optional.empty()));
        JdbcGrpcServiceStore grpcStore = new JdbcGrpcServiceStore(ds, SecretCipher.fromBase64(Optional.empty()));
        JdbcServerStore serverStore = new JdbcServerStore(ds);

        A2AAgentRecord a2a =
                a2aStore.create(a2a(UUID.randomUUID().toString(), "public-a2a", Visibility.PUBLIC, null, null, 0L));
        GrpcServiceRecord grpc =
                grpcStore.create(grpc(UUID.randomUUID().toString(), "public-grpc", Visibility.PUBLIC, null, null, 0L));

        String serverId = UUID.randomUUID().toString();
        serverStore.create(server(serverId, Visibility.PUBLIC, null, "owner-a", Set.of(a2a.id()), Set.of(grpc.id())));

        assertThatThrownBy(() -> a2aStore.update(copyA2AScope(a2a, Visibility.PRIVATE, null, "owner-a"), a2a.version()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("A2A agent scope mutation would invalidate Virtual Server association")
                .hasMessageContaining(serverId);

        assertThatThrownBy(() -> grpcStore.update(copyGrpcScope(grpc, Visibility.TEAM, "team-a", null), grpc.version()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("gRPC service scope mutation would invalidate Virtual Server association")
                .hasMessageContaining(serverId);

        A2AAgentRecord persistedA2A = a2aStore.get(a2a.id()).orElseThrow();
        GrpcServiceRecord persistedGrpc = grpcStore.get(grpc.id()).orElseThrow();
        assertThat(persistedA2A.visibility()).isEqualTo(Visibility.PUBLIC);
        assertThat(persistedA2A.version()).isEqualTo(a2a.version());
        assertThat(persistedGrpc.visibility()).isEqualTo(Visibility.PUBLIC);
        assertThat(persistedGrpc.version()).isEqualTo(grpc.version());
    }

    @Test
    void privateServerAllowsTeamScopeOnlyWhileOwnerMembershipMatches() throws Exception {
        DataSource ds = dataSource("a2a_grpc_scope_membership");
        JdbcA2AAgentStore a2aStore = new JdbcA2AAgentStore(ds, SecretCipher.fromBase64(Optional.empty()));
        JdbcGrpcServiceStore grpcStore = new JdbcGrpcServiceStore(ds, SecretCipher.fromBase64(Optional.empty()));
        JdbcServerStore serverStore = new JdbcServerStore(ds);

        String userId = UUID.randomUUID().toString();
        String teamA = UUID.randomUUID().toString();
        String teamB = UUID.randomUUID().toString();
        insertUser(ds, userId, "scope-owner");
        insertTeam(ds, teamA, "team-a");
        insertTeam(ds, teamB, "team-b");
        insertTeamMember(ds, teamA, userId);

        A2AAgentRecord a2a =
                a2aStore.create(a2a(UUID.randomUUID().toString(), "team-a2a", Visibility.PUBLIC, null, null, 0L));
        GrpcServiceRecord grpc =
                grpcStore.create(grpc(UUID.randomUUID().toString(), "team-grpc", Visibility.PUBLIC, null, null, 0L));

        serverStore.create(server(
                UUID.randomUUID().toString(), Visibility.PRIVATE, null, userId, Set.of(a2a.id()), Set.of(grpc.id())));

        A2AAgentRecord teamA2A = a2aStore.update(copyA2AScope(a2a, Visibility.TEAM, teamA, null), a2a.version());
        GrpcServiceRecord teamGrpc =
                grpcStore.update(copyGrpcScope(grpc, Visibility.TEAM, teamA, null), grpc.version());

        assertThat(teamA2A.visibility()).isEqualTo(Visibility.TEAM);
        assertThat(teamA2A.teamId()).isEqualTo(teamA);
        assertThat(teamGrpc.visibility()).isEqualTo(Visibility.TEAM);
        assertThat(teamGrpc.teamId()).isEqualTo(teamA);

        A2AAgentRecord renamed = new A2AAgentRecord(
                teamA2A.id(),
                teamA2A.name() + "-v2",
                teamA2A.endpointUrl(),
                teamA2A.agentType(),
                teamA2A.protocolVersion(),
                teamA2A.description(),
                teamA2A.passthroughHeaders(),
                teamA2A.authType(),
                teamA2A.authConfig(),
                teamA2A.tags(),
                teamA2A.timeoutMs(),
                teamA2A.enabled(),
                teamA2A.visibility(),
                teamA2A.teamId(),
                teamA2A.ownerId(),
                teamA2A.createdAt(),
                3L,
                teamA2A.version());
        A2AAgentRecord renamedWritten = a2aStore.update(renamed, teamA2A.version());
        assertThat(renamedWritten.name()).endsWith("-v2");

        assertThatThrownBy(() -> a2aStore.update(
                        copyA2AScope(renamedWritten, Visibility.TEAM, teamB, null), renamedWritten.version()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("A2A agent scope mutation would invalidate Virtual Server association");

        assertThatThrownBy(() ->
                        grpcStore.update(copyGrpcScope(teamGrpc, Visibility.TEAM, teamB, null), teamGrpc.version()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("gRPC service scope mutation would invalidate Virtual Server association");

        A2AAgentRecord persistedA2A = a2aStore.get(a2a.id()).orElseThrow();
        GrpcServiceRecord persistedGrpc = grpcStore.get(grpc.id()).orElseThrow();
        assertThat(persistedA2A.teamId()).isEqualTo(teamA);
        assertThat(persistedA2A.version()).isEqualTo(renamedWritten.version());
        assertThat(persistedGrpc.teamId()).isEqualTo(teamA);
        assertThat(persistedGrpc.version()).isEqualTo(teamGrpc.version());
    }

    private static DataSource dataSource(String name) throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:" + name + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(
                        ds, StandardDatabaseDialect.POSTGRESQL, List.of(new A2AJdbcModule(), new GrpcJdbcModule()))
                .migrate();
        return ds;
    }

    private static void insertUser(DataSource ds, String id, String username) throws Exception {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                     INSERT INTO clever_user
                     (id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version)
                     VALUES (?,?,?,?,?,?,?,?,?,?)
                     """)) {
            ps.setString(1, id);
            ps.setString(2, username);
            ps.setString(3, username + "@example.com");
            ps.setString(4, username);
            ps.setString(5, null);
            ps.setBoolean(6, true);
            ps.setBoolean(7, false);
            ps.setLong(8, 1L);
            ps.setLong(9, 1L);
            ps.setLong(10, 0L);
            ps.executeUpdate();
        }
    }

    private static void insertTeam(DataSource ds, String id, String name) throws Exception {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                     INSERT INTO clever_team(id,name,description,created_at,updated_at,version)
                     VALUES (?,?,?,?,?,?)
                     """)) {
            ps.setString(1, id);
            ps.setString(2, name);
            ps.setString(3, null);
            ps.setLong(4, 1L);
            ps.setLong(5, 1L);
            ps.setLong(6, 0L);
            ps.executeUpdate();
        }
    }

    private static void insertTeamMember(DataSource ds, String teamId, String userId) throws Exception {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO clever_team_member(team_id,user_id,created_at) VALUES (?,?,?)")) {
            ps.setString(1, teamId);
            ps.setString(2, userId);
            ps.setLong(3, 1L);
            ps.executeUpdate();
        }
    }

    private static A2AAgentRecord copyA2AScope(
            A2AAgentRecord value, Visibility visibility, String teamId, String ownerId) {
        return new A2AAgentRecord(
                value.id(),
                value.name(),
                value.endpointUrl(),
                value.agentType(),
                value.protocolVersion(),
                value.description(),
                value.passthroughHeaders(),
                value.authType(),
                value.authConfig(),
                value.tags(),
                value.timeoutMs(),
                value.enabled(),
                visibility,
                teamId,
                ownerId,
                value.createdAt(),
                2L,
                value.version());
    }

    private static GrpcServiceRecord copyGrpcScope(
            GrpcServiceRecord value, Visibility visibility, String teamId, String ownerId) {
        return new GrpcServiceRecord(
                value.id(),
                value.name(),
                value.target(),
                value.description(),
                value.reflectionEnabled(),
                value.tlsEnabled(),
                value.tlsCertPath(),
                value.tlsKeyPath(),
                value.grpcMetadata(),
                value.tags(),
                value.timeoutMs(),
                value.maxMessageBytes(),
                value.enabled(),
                visibility,
                teamId,
                ownerId,
                value.createdAt(),
                2L,
                value.version());
    }

    private static A2AAgentRecord a2a(
            String id, String name, Visibility visibility, String teamId, String ownerId, long version) {
        return new A2AAgentRecord(
                id,
                name,
                "https://example.com/" + name,
                "jsonrpc",
                "1.0",
                null,
                List.of(),
                "open",
                null,
                List.of(),
                null,
                true,
                visibility,
                teamId,
                ownerId,
                1L,
                1L,
                version);
    }

    private static GrpcServiceRecord grpc(
            String id, String name, Visibility visibility, String teamId, String ownerId, long version) {
        return new GrpcServiceRecord(
                id,
                name,
                "dns:///" + name + ".example.com:443",
                null,
                true,
                false,
                null,
                null,
                null,
                List.of(),
                1000L,
                1024L,
                true,
                visibility,
                teamId,
                ownerId,
                1L,
                1L,
                version);
    }

    private static ServerRecord server(
            String id, Visibility visibility, String teamId, String ownerId, Set<String> a2aIds, Set<String> grpcIds) {
        return new ServerRecord(
                id,
                "server-" + id.substring(0, 8),
                null,
                null,
                List.of(),
                true,
                visibility,
                teamId,
                ownerId,
                Set.of(),
                Set.of(),
                Set.of(),
                a2aIds,
                grpcIds,
                1L,
                1L,
                0L);
    }

    private record DriverManagerDataSource(String url) implements DataSource {
        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, "sa", "");
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }

        @Override
        public PrintWriter getLogWriter() {
            return DriverManager.getLogWriter();
        }

        @Override
        public void setLogWriter(PrintWriter out) {
            DriverManager.setLogWriter(out);
        }

        @Override
        public void setLoginTimeout(int seconds) {
            DriverManager.setLoginTimeout(seconds);
        }

        @Override
        public int getLoginTimeout() {
            return DriverManager.getLoginTimeout();
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("not a wrapper");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}
