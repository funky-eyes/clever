package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.localcatalog.LocalPromptRecord;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.localcatalog.LocalToolRecord;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.servers.ServerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcLocalCatalogAssociationScopeTest {
    private HikariDataSource dataSource;
    private JdbcLocalCatalogStore localStore;
    private JdbcServerStore serverStore;

    @BeforeEach
    void setUp() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:local-association-scope;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(4);
        dataSource = new HikariDataSource(config);
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.POSTGRESQL).migrate();
        localStore = new JdbcLocalCatalogStore(dataSource, SecretCipher.fromBase64(Optional.empty()));
        serverStore = new JdbcServerStore(dataSource);
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) dataSource.close();
    }

    @Test
    void publicServerPreventsAssociatedLocalEntitiesFromNarrowingScope() throws Exception {
        LocalToolRecord tool =
                localStore.createTool(tool(UUID.randomUUID().toString(), "tool", Visibility.PUBLIC, null, null, 0L));
        LocalResourceRecord resource = localStore.createResource(
                resource(UUID.randomUUID().toString(), "resource", Visibility.PUBLIC, null, null, 0L));
        LocalPromptRecord prompt = localStore.createPrompt(
                prompt(UUID.randomUUID().toString(), "prompt", Visibility.PUBLIC, null, null, 0L));

        serverStore.create(server(
                UUID.randomUUID().toString(),
                Visibility.PUBLIC,
                null,
                "owner-a",
                Set.of(tool.id()),
                Set.of(resource.id()),
                Set.of(prompt.id())));

        assertThatThrownBy(() ->
                        localStore.updateTool(copyToolScope(tool, Visibility.PRIVATE, null, "owner-a"), tool.version()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Tool scope mutation would invalidate Virtual Server association");

        assertThatThrownBy(() -> localStore.updateResource(
                        copyResourceScope(resource, Visibility.TEAM, "team-a", null), resource.version()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Resource scope mutation would invalidate Virtual Server association");

        assertThatThrownBy(() -> localStore.updatePrompt(
                        copyPromptScope(prompt, Visibility.PRIVATE, null, "owner-a"), prompt.version()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Prompt scope mutation would invalidate Virtual Server association");

        LocalToolRecord persistedTool = localStore.getTool(tool.id()).orElseThrow();
        LocalResourceRecord persistedResource =
                localStore.getResource(resource.id()).orElseThrow();
        LocalPromptRecord persistedPrompt = localStore.getPrompt(prompt.id()).orElseThrow();

        assertThat(persistedTool.visibility()).isEqualTo(Visibility.PUBLIC);
        assertThat(persistedTool.version()).isEqualTo(tool.version());
        assertThat(persistedResource.visibility()).isEqualTo(Visibility.PUBLIC);
        assertThat(persistedResource.version()).isEqualTo(resource.version());
        assertThat(persistedPrompt.visibility()).isEqualTo(Visibility.PUBLIC);
        assertThat(persistedPrompt.version()).isEqualTo(prompt.version());
    }

    @Test
    void privateServerAllowsTeamChildOnlyWhileItsOwnerIsTeamMember() throws Exception {
        String ownerId = UUID.randomUUID().toString();
        String allowedTeam = UUID.randomUUID().toString();
        String deniedTeam = UUID.randomUUID().toString();
        insertUser(ownerId, "owner");
        insertTeam(allowedTeam, "allowed");
        insertTeam(deniedTeam, "denied");
        insertTeamMember(allowedTeam, ownerId);

        LocalToolRecord tool = localStore.createTool(
                tool(UUID.randomUUID().toString(), "team-tool", Visibility.PUBLIC, null, null, 0L));
        serverStore.create(server(
                UUID.randomUUID().toString(),
                Visibility.PRIVATE,
                null,
                ownerId,
                Set.of(tool.id()),
                Set.of(),
                Set.of()));

        LocalToolRecord teamScoped =
                localStore.updateTool(copyToolScope(tool, Visibility.TEAM, allowedTeam, null), tool.version());

        assertThat(teamScoped.visibility()).isEqualTo(Visibility.TEAM);
        assertThat(teamScoped.teamId()).isEqualTo(allowedTeam);
        assertThat(teamScoped.version()).isGreaterThan(tool.version());

        assertThatThrownBy(() -> localStore.updateTool(
                        copyToolScope(teamScoped, Visibility.TEAM, deniedTeam, null), teamScoped.version()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Tool scope mutation would invalidate Virtual Server association");

        LocalToolRecord persisted = localStore.getTool(tool.id()).orElseThrow();
        assertThat(persisted.teamId()).isEqualTo(allowedTeam);
        assertThat(persisted.version()).isEqualTo(teamScoped.version());
    }

    @Test
    void sameAudienceScopeUpdateRemainsAllowedForAssociatedEntity() throws Exception {
        LocalToolRecord tool = localStore.createTool(
                tool(UUID.randomUUID().toString(), "rename-tool", Visibility.PUBLIC, null, null, 0L));
        serverStore.create(server(
                UUID.randomUUID().toString(),
                Visibility.PUBLIC,
                null,
                "owner-a",
                Set.of(tool.id()),
                Set.of(),
                Set.of()));

        LocalToolRecord renamed = new LocalToolRecord(
                tool.id(),
                "rename-tool-v2",
                tool.displayName(),
                tool.url(),
                tool.requestType(),
                tool.description(),
                tool.headers(),
                tool.inputSchema(),
                tool.outputSchema(),
                tool.annotations(),
                tool.extensionMetadata(),
                tool.jsonPathFilter(),
                tool.tags(),
                tool.authType(),
                tool.authConfig(),
                tool.rateLimit(),
                tool.timeoutMs(),
                tool.baseUrl(),
                tool.pathTemplate(),
                tool.queryMapping(),
                tool.headerMapping(),
                tool.cookieMapping(),
                tool.bodyMode(),
                tool.bodyArgument(),
                tool.bodyContentType(),
                tool.exposePassthrough(),
                tool.allowlist(),
                tool.pluginChainPre(),
                tool.pluginChainPost(),
                tool.enabled(),
                tool.visibility(),
                tool.teamId(),
                tool.ownerId(),
                tool.createdAt(),
                2L,
                tool.version());

        LocalToolRecord written = localStore.updateTool(renamed, tool.version());

        assertThat(written.name()).isEqualTo("rename-tool-v2");
        assertThat(written.visibility()).isEqualTo(Visibility.PUBLIC);
        assertThat(written.version()).isGreaterThan(tool.version());
    }

    private void insertUser(String id, String username) throws Exception {
        try (Connection c = dataSource.getConnection();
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

    private void insertTeam(String id, String name) throws Exception {
        try (Connection c = dataSource.getConnection();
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

    private void insertTeamMember(String teamId, String userId) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                     INSERT INTO clever_team_member(team_id,user_id,created_at) VALUES (?,?,?)
                     """)) {
            ps.setString(1, teamId);
            ps.setString(2, userId);
            ps.setLong(3, 1L);
            ps.executeUpdate();
        }
    }

    private static LocalToolRecord copyToolScope(
            LocalToolRecord value, Visibility visibility, String teamId, String ownerId) {
        return new LocalToolRecord(
                value.id(),
                value.name(),
                value.displayName(),
                value.url(),
                value.requestType(),
                value.description(),
                value.headers(),
                value.inputSchema(),
                value.outputSchema(),
                value.annotations(),
                value.extensionMetadata(),
                value.jsonPathFilter(),
                value.tags(),
                value.authType(),
                value.authConfig(),
                value.rateLimit(),
                value.timeoutMs(),
                value.baseUrl(),
                value.pathTemplate(),
                value.queryMapping(),
                value.headerMapping(),
                value.cookieMapping(),
                value.bodyMode(),
                value.bodyArgument(),
                value.bodyContentType(),
                value.exposePassthrough(),
                value.allowlist(),
                value.pluginChainPre(),
                value.pluginChainPost(),
                value.enabled(),
                visibility,
                teamId,
                ownerId,
                value.createdAt(),
                2L,
                value.version());
    }

    private static LocalResourceRecord copyResourceScope(
            LocalResourceRecord value, Visibility visibility, String teamId, String ownerId) {
        return new LocalResourceRecord(
                value.id(),
                value.uri(),
                value.name(),
                value.description(),
                value.mimeType(),
                value.content(),
                value.extensionMetadata(),
                value.tags(),
                value.enabled(),
                visibility,
                teamId,
                ownerId,
                value.createdAt(),
                2L,
                value.version());
    }

    private static LocalPromptRecord copyPromptScope(
            LocalPromptRecord value, Visibility visibility, String teamId, String ownerId) {
        return new LocalPromptRecord(
                value.id(),
                value.name(),
                value.displayName(),
                value.description(),
                value.template(),
                value.arguments(),
                value.tags(),
                value.enabled(),
                visibility,
                teamId,
                ownerId,
                value.createdAt(),
                2L,
                value.version());
    }

    private static LocalToolRecord tool(
            String id, String name, Visibility visibility, String teamId, String ownerId, long version) {
        return new LocalToolRecord(
                id,
                name,
                null,
                "https://example.com/" + name,
                "GET",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                "open",
                null,
                null,
                null,
                true,
                visibility,
                teamId,
                ownerId,
                1L,
                1L,
                version);
    }

    private static LocalResourceRecord resource(
            String id, String name, Visibility visibility, String teamId, String ownerId, long version) {
        return new LocalResourceRecord(
                id,
                "https://example.com/" + name,
                name,
                null,
                "text/plain",
                name,
                null,
                true,
                visibility,
                teamId,
                ownerId,
                1L,
                1L,
                version);
    }

    private static LocalPromptRecord prompt(
            String id, String name, Visibility visibility, String teamId, String ownerId, long version) {
        return new LocalPromptRecord(
                id, name, null, null, "Prompt " + name, null, null, true, visibility, teamId, ownerId, 1L, 1L, version);
    }

    private static ServerRecord server(
            String id,
            Visibility visibility,
            String teamId,
            String ownerId,
            Set<String> tools,
            Set<String> resources,
            Set<String> prompts) {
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
                tools,
                resources,
                prompts,
                Set.of(),
                Set.of(),
                1L,
                1L,
                0L);
    }
}
