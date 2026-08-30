package icu.funkye.clever.mcpapps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.persistence.DatabaseDialect;
import icu.funkye.clever.persistence.DatabaseDialectResolver;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import java.sql.Connection;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class JdbcAppBridgeSessionStoreTest {
    private HikariDataSource dataSource;
    private JdbcAppBridgeSessionStore store;

    @BeforeEach
    void setUp() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:appbridge;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(2);
        dataSource = new HikariDataSource(config);
        try (Connection connection = dataSource.getConnection()) {
            DatabaseDialect dialect = DatabaseDialectResolver.resolve(connection, "auto");
            new JdbcSchemaMigrator(dataSource, dialect).migrate();
        }
        store = new JdbcAppBridgeSessionStore(dataSource);
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) dataSource.close();
    }

    @Test
    void ownershipHostBindingAndExpiryAreCheckedInsideTheLookup() throws Exception {
        store.create(new AppBridgeSession(
                "bridge-1", "user-1", "host-session-1", "server-1", "ui://widgets/search", 100, 200));

        assertThat(store.findActive("bridge-1", "user-1", "host-session-1", 150)).isPresent();
        assertThat(store.findActive("bridge-1", "user-2", "host-session-1", 150)).isEmpty();
        assertThat(store.findActive("bridge-1", "user-1", "host-session-2", 150)).isEmpty();
        assertThat(store.findActive("bridge-1", "user-1", "host-session-1", 200)).isEmpty();
        assertThat(store.deleteOwned("bridge-1", "user-2")).isFalse();
        assertThat(store.deleteOwned("bridge-1", "user-1")).isTrue();
    }

    @Test
    void expiredCleanupIsBoundedAndNeverDeletesActiveRows() throws Exception {
        store.create(new AppBridgeSession("expired-1", "u", "h", "s", "ui://one", 1, 10));
        store.create(new AppBridgeSession("expired-2", "u", "h", "s", "ui://two", 1, 20));
        store.create(new AppBridgeSession("active", "u", "h", "s", "ui://active", 1, 100));

        assertThat(store.deleteExpired(50, 1)).isEqualTo(1);
        assertThat(store.findActive("active", "u", "h", 50)).isPresent();
        assertThat(store.deleteExpired(50, 10)).isEqualTo(1);
        assertThat(store.findActive("active", "u", "h", 50)).isPresent();
        assertThat(store.deleteExpired(50, 10)).isZero();
    }

    @Test
    void serviceIsDisabledByDefaultAndCreatesOpaqueBoundSessionsOnlyWhenEnabled() throws Exception {
        AppBridgeSessionService disabled = new AppBridgeSessionService(
                new McpAppsPolicy(false), store, Duration.ofMinutes(5));
        assertThatThrownBy(() -> disabled.create("user-1", "host-1", "server-1", "ui://widgets/search", 100))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("disabled");

        AppBridgeSessionService enabled = new AppBridgeSessionService(
                new McpAppsPolicy(true), store, Duration.ofMinutes(5));
        AppBridgeSession session = enabled.create("user-1", "host-1", "server-1", "ui://widgets/search", 1_000);
        assertThat(session.id()).hasSize(43).doesNotContain("user-1", "host-1");
        assertThat(session.expiresAt()).isEqualTo(301_000);
        assertThat(enabled.resolve(session.id(), "user-1", "host-1", 2_000)).contains(session);
        assertThat(enabled.resolve(session.id(), "other", "host-1", 2_000)).isEmpty();
    }
}
