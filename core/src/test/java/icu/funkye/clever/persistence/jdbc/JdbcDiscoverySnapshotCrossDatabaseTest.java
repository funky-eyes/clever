package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.persistence.DatabaseDialect;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Requires a dedicated disposable database: the snapshot loader scans the whole catalog. */
class JdbcDiscoverySnapshotCrossDatabaseTest {
    @Test
    void h2() throws Exception {
        exercise(
                "jdbc:h2:mem:discovery-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
                "sa",
                "",
                StandardDatabaseDialect.H2);
    }

    @Test
    void postgres() throws Exception {
        isolated();
        String url = System.getenv("CLEVER_TEST_POSTGRES_URL");
        assumeTrue(url != null && !url.isBlank(), "disposable PostgreSQL not configured");
        exercise(
                url,
                System.getenv("CLEVER_TEST_POSTGRES_USER"),
                System.getenv("CLEVER_TEST_POSTGRES_PASSWORD"),
                StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    void mysql() throws Exception {
        isolated();
        String url = System.getenv("CLEVER_TEST_MYSQL_URL");
        assumeTrue(url != null && !url.isBlank(), "disposable MySQL not configured");
        exercise(
                url,
                System.getenv("CLEVER_TEST_MYSQL_USER"),
                System.getenv("CLEVER_TEST_MYSQL_PASSWORD"),
                StandardDatabaseDialect.MYSQL);
    }

    private static void isolated() {
        assumeTrue(
                "true".equals(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")), "explicit disposable DB opt-in required");
    }

    private static void exercise(String url, String user, String password, DatabaseDialect dialect) throws Exception {
        HikariConfig cfg = new HikariConfig();
        cfg.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
        cfg.setJdbcUrl(url);
        if (user != null) cfg.setUsername(user);
        if (password != null) cfg.setPassword(password);
        cfg.setMaximumPoolSize(4);
        try (HikariDataSource ds = new HikariDataSource(cfg)) {
            new JdbcSchemaMigrator(ds, dialect).migrate();
            SecretCipher cipher = SecretCipher.fromBase64(Optional.empty());
            JdbcRegistryStore store = new JdbcRegistryStore(ds, cipher);
            String gatewayId = UUID.randomUUID().toString();
            String toolId = UUID.randomUUID().toString();
            long now = System.currentTimeMillis();
            var gateway = new GatewayRecord(
                    gatewayId,
                    "snapshot-" + gatewayId,
                    "https://example.invalid/mcp",
                    "streamable_http",
                    "open",
                    null,
                    true,
                    Visibility.PRIVATE,
                    null,
                    "snapshot-test",
                    Map.of(),
                    List.of(),
                    now,
                    now,
                    1,
                    0,
                    0,
                    0);
            var tool = new ToolRecord(
                    toolId,
                    gatewayId,
                    "tool-" + toolId,
                    "before",
                    JsonMapper.builderWithJackson2Defaults()
                            .build()
                            .createObjectNode()
                            .put("type", "object"),
                    null,
                    null,
                    null,
                    true,
                    Visibility.PRIVATE,
                    null,
                    "snapshot-test",
                    now,
                    now,
                    1);
            store.createGateway(gateway);
            try {
                store.replaceSnapshot(gatewayId, List.of(tool), List.of(), List.of());
                var snapshot = new JdbcGatewayToolSnapshotLoader(ds, cipher).load();
                CountDownLatch firstRead = new CountDownLatch(1);
                CountDownLatch changed = new CountDownLatch(1);
                DataSource fenced = pauseAfterGatewayRead(ds, firstRead, changed);
                var loader = new JdbcGatewayToolSnapshotLoader(fenced, cipher);
                try (var executor = Executors.newSingleThreadExecutor()) {
                    var future = executor.submit(
                            (java.util.concurrent.Callable<JdbcGatewayToolSnapshotLoader.Snapshot>) loader::load);
                    assertThat(firstRead.await(15, TimeUnit.SECONDS))
                            .as("snapshot first read")
                            .isTrue();
                    try (Connection c = ds.getConnection()) {
                        c.setAutoCommit(false);
                        try (PreparedStatement g = c.prepareStatement("UPDATE clever_gateway SET url=? WHERE id=?");
                                PreparedStatement t =
                                        c.prepareStatement("UPDATE clever_tool SET description=? WHERE id=?")) {
                            g.setString(1, "https://example.invalid/new");
                            g.setString(2, gatewayId);
                            t.setString(1, "after");
                            t.setString(2, toolId);
                            assertThat(g.executeUpdate()).isEqualTo(1);
                            assertThat(t.executeUpdate()).isEqualTo(1);
                            c.commit();
                        }
                    } finally {
                        changed.countDown();
                    }
                    var overlapping = future.get(20, TimeUnit.SECONDS);
                    assertThat(snapshot.getGateway(gatewayId).orElseThrow().url())
                            .isEqualTo("https://example.invalid/mcp");
                    assertThat(snapshot.getTool(toolId).orElseThrow().description())
                            .isEqualTo("before");
                    var fresh = new JdbcGatewayToolSnapshotLoader(ds, cipher).load();
                    // The read that straddled commit must discard the old gateway paired with the new tool.
                    assertThat(overlapping.sameData(snapshot)).isFalse();
                    assertThat(overlapping.sameData(fresh)).isTrue();
                    assertThat(fresh.getGateway(gatewayId).orElseThrow().url())
                            .isEqualTo("https://example.invalid/new");
                    assertThat(fresh.getTool(toolId).orElseThrow().description())
                            .isEqualTo("after");
                } finally {
                    changed.countDown();
                }
            } finally {
                store.deleteGateway(gatewayId);
            }
        }
    }

    private static DataSource pauseAfterGatewayRead(
            DataSource source, CountDownLatch firstRead, CountDownLatch changed) {
        return (DataSource) Proxy.newProxyInstance(
                JdbcDiscoverySnapshotCrossDatabaseTest.class.getClassLoader(),
                new Class<?>[] {DataSource.class},
                (proxy, method, args) -> {
                    try {
                        Object result = method.invoke(source, args);
                        if (!"getConnection".equals(method.getName())) return result;
                        Connection connection = (Connection) result;
                        return Proxy.newProxyInstance(
                                JdbcDiscoverySnapshotCrossDatabaseTest.class.getClassLoader(),
                                new Class<?>[] {Connection.class},
                                (p, m, a) -> {
                                    try {
                                        Object value = m.invoke(connection, a);
                                        if (!"prepareStatement".equals(m.getName())
                                                || a == null
                                                || a.length == 0
                                                || !(a[0] instanceof String sql)
                                                || !sql.contains("SELECT g.*")) return value;
                                        PreparedStatement statement = (PreparedStatement) value;
                                        return Proxy.newProxyInstance(
                                                JdbcDiscoverySnapshotCrossDatabaseTest.class.getClassLoader(),
                                                new Class<?>[] {PreparedStatement.class},
                                                (sp, sm, sa) -> {
                                                    try {
                                                        Object output = sm.invoke(statement, sa);
                                                        if ("executeQuery".equals(sm.getName())) {
                                                            firstRead.countDown();
                                                            if (!changed.await(15, TimeUnit.SECONDS))
                                                                throw new IllegalStateException("writer timed out");
                                                        }
                                                        return output;
                                                    } catch (InvocationTargetException e) {
                                                        throw e.getCause();
                                                    }
                                                });
                                    } catch (InvocationTargetException e) {
                                        throw e.getCause();
                                    }
                                });
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }
}
