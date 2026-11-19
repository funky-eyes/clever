package icu.funkye.clever.localcatalog;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcLocalCatalogStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class JdbcLocalCatalogDeleteVersionTest {
    private HikariDataSource dataSource;
    private JdbcLocalCatalogStore store;

    @BeforeEach
    void setUp() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:local-catalog-delete-version;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(2);
        dataSource = new HikariDataSource(config);
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.POSTGRESQL).migrate();
        store = new JdbcLocalCatalogStore(dataSource, SecretCipher.fromBase64(Optional.empty()));
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) dataSource.close();
    }

    @Test
    void staleAuthorizedDeleteCannotRemoveNewerLocalCatalogMutations() throws Exception {
        LocalToolRecord tool = store.createTool(tool("tool-1", "tool-v1", 1L, 1L, 0L));
        LocalToolRecord toolV2 =
                store.updateTool(tool(tool.id(), "tool-v2", tool.createdAt(), 2L, tool.version()), tool.version());

        assertThat(store.deleteToolIfVersion(tool.id(), tool.version())).isFalse();
        assertThat(store.getTool(tool.id()).orElseThrow().name()).isEqualTo("tool-v2");
        assertThat(store.deleteToolIfVersion(toolV2.id(), toolV2.version())).isTrue();

        LocalResourceRecord resource = store.createResource(resource("resource-1", "resource-v1", 1L, 1L, 0L));
        LocalResourceRecord resourceV2 = store.updateResource(
                resource(resource.id(), "resource-v2", resource.createdAt(), 2L, resource.version()),
                resource.version());

        assertThat(store.deleteResourceIfVersion(resource.id(), resource.version()))
                .isFalse();
        assertThat(store.getResource(resource.id()).orElseThrow().name()).isEqualTo("resource-v2");
        assertThat(store.deleteResourceIfVersion(resourceV2.id(), resourceV2.version()))
                .isTrue();

        LocalPromptRecord prompt = store.createPrompt(prompt("prompt-1", "prompt-v1", 1L, 1L, 0L));
        LocalPromptRecord promptV2 = store.updatePrompt(
                prompt(prompt.id(), "prompt-v2", prompt.createdAt(), 2L, prompt.version()), prompt.version());

        assertThat(store.deletePromptIfVersion(prompt.id(), prompt.version())).isFalse();
        assertThat(store.getPrompt(prompt.id()).orElseThrow().name()).isEqualTo("prompt-v2");
        assertThat(store.deletePromptIfVersion(promptV2.id(), promptV2.version()))
                .isTrue();
    }

    private static LocalToolRecord tool(String id, String name, long createdAt, long updatedAt, long version) {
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
                Visibility.PUBLIC,
                null,
                null,
                createdAt,
                updatedAt,
                version);
    }

    private static LocalResourceRecord resource(String id, String name, long createdAt, long updatedAt, long version) {
        return new LocalResourceRecord(
                id,
                "https://example.com/resources/" + name,
                name,
                null,
                "text/plain",
                name,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                createdAt,
                updatedAt,
                version);
    }

    private static LocalPromptRecord prompt(String id, String name, long createdAt, long updatedAt, long version) {
        return new LocalPromptRecord(
                id,
                name,
                null,
                null,
                "Prompt " + name,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                createdAt,
                updatedAt,
                version);
    }
}
