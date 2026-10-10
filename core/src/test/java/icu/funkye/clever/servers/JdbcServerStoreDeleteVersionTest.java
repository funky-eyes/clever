package icu.funkye.clever.servers;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcServerStore;
import icu.funkye.clever.registry.Visibility;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class JdbcServerStoreDeleteVersionTest {
    private HikariDataSource dataSource;
    private JdbcServerStore store;

    @BeforeEach
    void setUp() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:server-delete-version;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(2);
        dataSource = new HikariDataSource(config);
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.POSTGRESQL).migrate();
        store = new JdbcServerStore(dataSource);
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) dataSource.close();
    }

    @Test
    void staleAuthorizedDeleteCannotRemoveNewerServerMutation() throws Exception {
        ServerRecord created = store.create(server("server-1", "initial", 1L, 1L, 0L));

        ServerRecord updated = store.update(server(
                created.id(), "new-private-state", created.createdAt(), 2L, created.version()));

        assertThat(updated.version()).isGreaterThan(created.version());
        assertThat(store.deleteIfVersion(created.id(), created.version())).isFalse();

        ServerRecord persisted = store.get(created.id()).orElseThrow();
        assertThat(persisted.name()).isEqualTo("new-private-state");
        assertThat(persisted.visibility()).isEqualTo(Visibility.PRIVATE);
        assertThat(persisted.version()).isEqualTo(updated.version());

        assertThat(store.deleteIfVersion(updated.id(), updated.version())).isTrue();
        assertThat(store.get(updated.id())).isEmpty();
    }

    private static ServerRecord server(
            String id, String name, long createdAt, long updatedAt, long version) {
        return new ServerRecord(
                id,
                name,
                null,
                null,
                List.of(),
                true,
                "initial".equals(name) ? Visibility.PUBLIC : Visibility.PRIVATE,
                null,
                "owner-1",
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of(),
                createdAt,
                updatedAt,
                version);
    }
}
