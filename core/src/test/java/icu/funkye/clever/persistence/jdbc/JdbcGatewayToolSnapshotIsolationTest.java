package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.servers.ServerRecord;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcGatewayToolSnapshotIsolationTest {
    @Test
    void rejectsAConnectionThatDoesNotReportRequiredIsolationBeforeAnyQuery() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:isolation-" + UUID.randomUUID());
        config.setUsername("sa");
        AtomicInteger queries = new AtomicInteger();
        try (HikariDataSource backing = new HikariDataSource(config)) {
            DataSource source = (DataSource) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                        try {
                            Object value = method.invoke(backing, args);
                            if ("getConnection".equals(method.getName())) {
                                Connection delegate = (Connection) value;
                                return Proxy.newProxyInstance(
                                        getClass().getClassLoader(),
                                        new Class<?>[] {Connection.class},
                                        (connectionProxy, connectionMethod, connectionArgs) -> {
                                            if ("getTransactionIsolation".equals(connectionMethod.getName()))
                                                return Connection.TRANSACTION_READ_COMMITTED;
                                            if ("prepareStatement".equals(connectionMethod.getName()))
                                                queries.incrementAndGet();
                                            try {
                                                return connectionMethod.invoke(delegate, connectionArgs);
                                            } catch (InvocationTargetException e) {
                                                throw e.getCause();
                                            }
                                        });
                            }
                            return value;
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
            var loader = new JdbcGatewayToolSnapshotLoader(source, SecretCipher.fromBase64(Optional.empty()));
            assertThatThrownBy(loader::load)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Consistent snapshot isolation required");
            assertThat(queries).hasValue(0);
        }
    }

    @Test
    void h2StandaloneSnapshotKeepsSameViewForATableFirstReadAfterConcurrentCommit() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:shadow-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setMaximumPoolSize(4);
        try (HikariDataSource backing = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(backing, StandardDatabaseDialect.H2).migrate();
            var serverStore = new JdbcServerStore(backing);
            serverStore.create(new ServerRecord(
                    "s",
                    "server",
                    "before",
                    null,
                    List.of(),
                    true,
                    Visibility.PUBLIC,
                    null,
                    "owner",
                    Set.of(),
                    Set.of(),
                    Set.of(),
                    Set.of(),
                    Set.of(),
                    1,
                    1,
                    1));
            CountDownLatch firstRead = new CountDownLatch(1);
            CountDownLatch writerDone = new CountDownLatch(1);
            DataSource paused = pauseAfterGatewayRead(backing, firstRead, writerDone);
            var loader = new JdbcGatewayToolSnapshotLoader(
                    paused,
                    SecretCipher.fromBase64(Optional.empty()),
                    new JdbcToolDiscoverySnapshotData.Capabilities(false, false, false));
            try (var executor = Executors.newSingleThreadExecutor()) {
                var future = executor.submit(
                        (java.util.concurrent.Callable<JdbcGatewayToolSnapshotLoader.Snapshot>) loader::load);
                assertThat(firstRead.await(10, TimeUnit.SECONDS)).isTrue();
                try (Connection writer = backing.getConnection();
                        PreparedStatement update =
                                writer.prepareStatement("UPDATE clever_server SET description=? WHERE id=?")) {
                    update.setString(1, "after");
                    update.setString(2, "s");
                    assertThat(update.executeUpdate()).isEqualTo(1);
                } finally {
                    writerDone.countDown();
                }
                assertThat(future.get(15, TimeUnit.SECONDS)
                                .discovery()
                                .servers()
                                .get("s")
                                .description())
                        .isEqualTo("before");
                assertThat(loader.load().discovery().servers().get("s").description())
                        .isEqualTo("after");
            } finally {
                writerDone.countDown();
            }
        }
    }

    private static DataSource pauseAfterGatewayRead(
            DataSource backing, CountDownLatch firstRead, CountDownLatch writerDone) {
        return (DataSource) Proxy.newProxyInstance(
                JdbcGatewayToolSnapshotIsolationTest.class.getClassLoader(),
                new Class<?>[] {DataSource.class},
                (proxy, method, args) -> {
                    try {
                        Object result = method.invoke(backing, args);
                        if (!"getConnection".equals(method.getName())) return result;
                        Connection connection = (Connection) result;
                        return Proxy.newProxyInstance(
                                JdbcGatewayToolSnapshotIsolationTest.class.getClassLoader(),
                                new Class<?>[] {Connection.class},
                                (cp, cm, ca) -> {
                                    try {
                                        Object value = cm.invoke(connection, ca);
                                        if (!"prepareStatement".equals(cm.getName())
                                                || ca == null
                                                || ca.length == 0
                                                || !(ca[0] instanceof String sql)
                                                || !sql.contains("SELECT g.*")) return value;
                                        PreparedStatement statement = (PreparedStatement) value;
                                        return Proxy.newProxyInstance(
                                                JdbcGatewayToolSnapshotIsolationTest.class.getClassLoader(),
                                                new Class<?>[] {PreparedStatement.class},
                                                (sp, sm, sa) -> {
                                                    try {
                                                        Object output = sm.invoke(statement, sa);
                                                        if ("executeQuery".equals(sm.getName())) {
                                                            firstRead.countDown();
                                                            if (!writerDone.await(10, TimeUnit.SECONDS))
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
