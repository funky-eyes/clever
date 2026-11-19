package icu.funkye.clever.mcpapps;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.persistence.DatabaseDialect;
import icu.funkye.clever.persistence.DatabaseDialectResolver;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
        store.create(session("bridge-1", "user-1", "host-session-1", 100, 200));

        assertThat(store.findActive("bridge-1", "user-1", "host-session-1", 150))
                .isPresent();
        assertThat(store.findActive("bridge-1", "user-2", "host-session-1", 150))
                .isEmpty();
        assertThat(store.findActive("bridge-1", "user-1", "host-session-2", 150))
                .isEmpty();
        assertThat(store.findActive("bridge-1", "user-1", "host-session-1", 200))
                .isEmpty();
        assertThat(store.deleteOwned("bridge-1", "user-2")).isFalse();
        assertThat(store.deleteOwned("bridge-1", "user-1")).isTrue();
    }

    @Test
    void workloadBindingIsCheckedInsideLookupAndLifecycleCas() throws Exception {
        AppBridgeSession bound = new AppBridgeSession(
                "bridge-workload",
                "user-1",
                "workload-a",
                "host-1",
                "server-1",
                "ui://widgets/search",
                1_000,
                2_000,
                AppBridgeLifecycleState.CREATED);
        store.create(bound);

        assertThat(store.findActive("bridge-workload", "user-1", "workload-a", "host-1", 1_500))
                .contains(bound);
        assertThat(store.findActive("bridge-workload", "user-1", "workload-b", "host-1", 1_500))
                .isEmpty();
        assertThat(store.findActive("bridge-workload", "user-1", null, "host-1", 1_500))
                .isEmpty();

        assertThat(store.transitionLifecycle(
                        "bridge-workload",
                        "user-1",
                        "workload-b",
                        "host-1",
                        AppBridgeLifecycleState.CREATED,
                        AppBridgeLifecycleState.INITIALIZING,
                        1_500))
                .isFalse();
        assertThat(store.transitionLifecycle(
                        "bridge-workload",
                        "user-1",
                        null,
                        "host-1",
                        AppBridgeLifecycleState.CREATED,
                        AppBridgeLifecycleState.INITIALIZING,
                        1_500))
                .isFalse();
        assertThat(store.transitionLifecycle(
                        "bridge-workload",
                        "user-1",
                        "workload-a",
                        "host-1",
                        AppBridgeLifecycleState.CREATED,
                        AppBridgeLifecycleState.INITIALIZING,
                        1_500))
                .isTrue();
        assertThat(store.findActive("bridge-workload", "user-1", "workload-a", "host-1", 1_500))
                .get()
                .extracting(AppBridgeSession::lifecycleState)
                .isEqualTo(AppBridgeLifecycleState.INITIALIZING);
    }

    @Test
    void lifecycleCasRequiresOwnerHostExpectedStateAndLiveSession() throws Exception {
        store.create(session("bridge-cas", "user-1", "host-1", 1_000, 2_000));

        assertThat(store.transitionLifecycle(
                        "bridge-cas",
                        "other-user",
                        "host-1",
                        AppBridgeLifecycleState.CREATED,
                        AppBridgeLifecycleState.INITIALIZING,
                        1_500))
                .isFalse();
        assertThat(store.transitionLifecycle(
                        "bridge-cas",
                        "user-1",
                        "other-host",
                        AppBridgeLifecycleState.CREATED,
                        AppBridgeLifecycleState.INITIALIZING,
                        1_500))
                .isFalse();
        assertThat(store.transitionLifecycle(
                        "bridge-cas",
                        "user-1",
                        "host-1",
                        AppBridgeLifecycleState.INITIALIZING,
                        AppBridgeLifecycleState.INITIALIZED,
                        1_500))
                .isFalse();
        assertThat(store.transitionLifecycle(
                        "bridge-cas",
                        "user-1",
                        "host-1",
                        AppBridgeLifecycleState.CREATED,
                        AppBridgeLifecycleState.INITIALIZING,
                        2_000))
                .isFalse();

        assertThat(store.transitionLifecycle(
                        "bridge-cas",
                        "user-1",
                        "host-1",
                        AppBridgeLifecycleState.CREATED,
                        AppBridgeLifecycleState.INITIALIZING,
                        1_500))
                .isTrue();
        assertThat(store.transitionLifecycle(
                        "bridge-cas",
                        "user-1",
                        "host-1",
                        AppBridgeLifecycleState.CREATED,
                        AppBridgeLifecycleState.INITIALIZING,
                        1_500))
                .isFalse();
        assertThat(store.findActive("bridge-cas", "user-1", "host-1", 1_500))
                .get()
                .extracting(AppBridgeSession::lifecycleState)
                .isEqualTo(AppBridgeLifecycleState.INITIALIZING);

        assertThat(store.transitionLifecycle(
                        "bridge-cas",
                        "user-1",
                        "host-1",
                        AppBridgeLifecycleState.INITIALIZING,
                        AppBridgeLifecycleState.INITIALIZE_READY,
                        1_500))
                .isTrue();
        assertThat(store.findActive("bridge-cas", "user-1", "host-1", 1_500))
                .get()
                .extracting(AppBridgeSession::lifecycleState)
                .isEqualTo(AppBridgeLifecycleState.INITIALIZE_READY);
        assertThat(store.transitionLifecycle(
                        "bridge-cas",
                        "user-1",
                        "host-1",
                        AppBridgeLifecycleState.INITIALIZE_READY,
                        AppBridgeLifecycleState.INITIALIZED,
                        1_500))
                .isTrue();
        assertThat(store.findActive("bridge-cas", "user-1", "host-1", 1_500))
                .get()
                .extracting(AppBridgeSession::lifecycleState)
                .isEqualTo(AppBridgeLifecycleState.INITIALIZED);
    }

    @Test
    void expiredCleanupIsBoundedAndNeverDeletesActiveRows() throws Exception {
        store.create(session("expired-1", "u", "h", 1, 10));
        store.create(session("expired-2", "u", "h", 1, 20));
        store.create(session("active", "u", "h", 1, 100));

        assertThat(store.deleteExpired(50, 1)).isEqualTo(1);
        assertThat(store.findActive("active", "u", "h", 50)).isPresent();
        assertThat(store.deleteExpired(50, 10)).isEqualTo(1);
        assertThat(store.findActive("active", "u", "h", 50)).isPresent();
        assertThat(store.deleteExpired(50, 10)).isZero();
    }

    @Test
    void serviceIsDisabledByDefaultAndCreatesOpaqueBoundSessionsOnlyWhenEnabled() throws Exception {
        AppBridgeSessionService disabled =
                new AppBridgeSessionService(new McpAppsPolicy(false), store, Duration.ofMinutes(5));
        assertThatThrownBy(() -> disabled.create("user-1", "host-1", "server-1", "ui://widgets/search", 100))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("disabled");

        AppBridgeSessionService enabled =
                new AppBridgeSessionService(new McpAppsPolicy(true), store, Duration.ofMinutes(5));
        AppBridgeSession session = enabled.create("user-1", "host-1", "server-1", "ui://widgets/search", 1_000);
        assertThat(session.id()).hasSize(43).doesNotContain("user-1", "host-1");
        assertThat(session.expiresAt()).isEqualTo(301_000);
        assertThat(session.lifecycleState()).isEqualTo(AppBridgeLifecycleState.CREATED);
        assertThat(enabled.resolve(session.id(), "user-1", "host-1", 2_000)).contains(session);
        assertThat(enabled.resolve(session.id(), "other", "host-1", 2_000)).isEmpty();

        AppBridgeSession initializing =
                enabled.beginInitialization(session, 2_000).orElseThrow();
        assertThat(initializing.lifecycleState()).isEqualTo(AppBridgeLifecycleState.INITIALIZING);
        assertThat(enabled.completeInitialization(initializing, 2_000)).isEmpty();
        AppBridgeSession ready =
                enabled.markInitializationReady(initializing, 2_000).orElseThrow();
        assertThat(ready.lifecycleState()).isEqualTo(AppBridgeLifecycleState.INITIALIZE_READY);
        AppBridgeSession initialized =
                enabled.completeInitialization(ready, 2_000).orElseThrow();
        assertThat(initialized.lifecycleState()).isEqualTo(AppBridgeLifecycleState.INITIALIZED);
        assertThat(enabled.resolve(session.id(), "user-1", "host-1", 2_000))
                .get()
                .extracting(AppBridgeSession::lifecycleState)
                .isEqualTo(AppBridgeLifecycleState.INITIALIZED);
    }

    private static AppBridgeSession session(String id, String subject, String host, long createdAt, long expiresAt) {
        return new AppBridgeSession(
                id,
                subject,
                host,
                "server-1",
                "ui://widgets/search",
                createdAt,
                expiresAt,
                AppBridgeLifecycleState.CREATED);
    }
}
