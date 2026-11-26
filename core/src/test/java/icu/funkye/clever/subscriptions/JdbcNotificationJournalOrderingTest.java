package icu.funkye.clever.subscriptions;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcNotificationJournal;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcNotificationJournalOrderingTest {
    private HikariDataSource dataSource;
    private ExecutorService executor;
    private CountDownLatch releaseFirstInsert;

    @BeforeEach
    void setUp() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:notification-journal-ordering;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(4);
        dataSource = new HikariDataSource(config);
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.POSTGRESQL).migrate();
        executor = Executors.newFixedThreadPool(2);
        releaseFirstInsert = new CountDownLatch(1);
    }

    @AfterEach
    void tearDown() {
        releaseFirstInsert.countDown();
        if (executor != null) executor.shutdownNow();
        if (dataSource != null) dataSource.close();
    }

    @Test
    void concurrentPublishersCannotCommitHigherSequenceBeforeLowerSequence() throws Exception {
        CountDownLatch firstInsertReached = new CountDownLatch(1);
        CountDownLatch secondFenceAttempted = new CountDownLatch(1);
        AtomicBoolean blockFirstInsert = new AtomicBoolean(true);
        AtomicInteger fenceAttempts = new AtomicInteger();

        DataSource intercepted = intercept(dataSource, (sql, method) -> {
            if ("executeQuery".equals(method)
                    && sql.contains("clever_notification_publish_fence")
                    && fenceAttempts.incrementAndGet() == 2) {
                secondFenceAttempted.countDown();
            }
            if ("executeUpdate".equals(method)
                    && sql.contains("INSERT INTO clever_notification_event")
                    && blockFirstInsert.compareAndSet(true, false)) {
                firstInsertReached.countDown();
                if (!releaseFirstInsert.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to release first notification insert");
                }
            }
        });
        JdbcNotificationJournal journal =
                new JdbcNotificationJournal(intercepted, SecretCipher.fromBase64(Optional.empty()));

        Future<Long> first = executor.submit(() -> journal.publish(event("first")));
        assertThat(firstInsertReached.await(5, TimeUnit.SECONDS)).isTrue();

        Future<Long> second = executor.submit(() -> journal.publish(event("second")));
        assertThat(secondFenceAttempted.await(5, TimeUnit.SECONDS)).isTrue();

        assertThatThrownBy(() -> second.get(150, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);

        releaseFirstInsert.countDown();

        long firstSequence = first.get(5, TimeUnit.SECONDS);
        long secondSequence = second.get(5, TimeUnit.SECONDS);
        assertThat(firstSequence).isLessThan(secondSequence);

        List<NotificationEvent> events = journal.readAfter(0, 10);
        assertThat(events).extracting(NotificationEvent::sequence).containsExactly(firstSequence, secondSequence);
        assertThat(events).extracting(NotificationEvent::entityId).containsExactly("first", "second");
    }

    @Test
    void cursorSnapshotWaitsForInFlightPublicationCommit() throws Exception {
        CountDownLatch insertReached = new CountDownLatch(1);
        CountDownLatch releaseInsert = new CountDownLatch(1);
        AtomicBoolean blockInsert = new AtomicBoolean(true);
        DataSource intercepted = intercept(dataSource, (sql, method) -> {
            if ("executeUpdate".equals(method)
                    && sql.contains("INSERT INTO clever_notification_event")
                    && blockInsert.compareAndSet(true, false)) {
                insertReached.countDown();
                if (!releaseInsert.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to release notification insert");
                }
            }
        });
        JdbcNotificationJournal journal =
                new JdbcNotificationJournal(intercepted, SecretCipher.fromBase64(Optional.empty()));

        Future<Long> publish = executor.submit(() -> journal.publish(event("before-cursor")));
        assertThat(insertReached.await(5, TimeUnit.SECONDS)).isTrue();

        Future<Long> cursor = executor.submit(journal::latestSequence);
        assertThatThrownBy(() -> cursor.get(150, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);

        releaseInsert.countDown();

        long publishedSequence = publish.get(5, TimeUnit.SECONDS);
        assertThat(cursor.get(5, TimeUnit.SECONDS)).isEqualTo(publishedSequence);
    }

    @Test
    void directPublishPreparesEncryptedFieldsBeforeTakingGlobalFence() throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("DELETE FROM clever_notification_publish_fence WHERE id=1")) {
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
        JdbcNotificationJournal journal =
                new JdbcNotificationJournal(dataSource, SecretCipher.fromBase64(Optional.empty()));
        NotificationEventDraft encrypted = new NotificationEventDraft(
                NotificationEventType.RESOURCE_UPDATED,
                NotificationEventType.RESOURCE_UPDATED.defaultPermission(),
                Visibility.PUBLIC,
                null,
                null,
                null,
                null,
                "resource-1",
                "https://example.test/secret",
                Set.of(),
                null,
                System.currentTimeMillis());

        assertThatThrownBy(() -> journal.publish(encrypted))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CLEVER_ENCRYPTION_KEY")
                .hasMessageNotContaining("publish fence");
    }

    @Test
    void concurrentRetentionReplicasAdvanceWithoutSelectingSameRow() throws Exception {
        JdbcNotificationJournal plain =
                new JdbcNotificationJournal(dataSource, SecretCipher.fromBase64(Optional.empty()));
        plain.publish(event("retention-1"));
        plain.publish(event("retention-2"));
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("UPDATE clever_notification_event SET published_at=1")) {
            assertThat(ps.executeUpdate()).isEqualTo(2);
        }

        CountDownLatch firstDeleteReached = new CountDownLatch(1);
        CountDownLatch releaseFirstDelete = new CountDownLatch(1);
        AtomicBoolean blockFirstDelete = new AtomicBoolean(true);
        DataSource intercepted = intercept(dataSource, (sql, method) -> {
            if ("executeBatch".equals(method)
                    && sql.contains("DELETE FROM clever_notification_event WHERE sequence=? AND published_at<?")
                    && blockFirstDelete.compareAndSet(true, false)) {
                firstDeleteReached.countDown();
                if (!releaseFirstDelete.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to release first retention delete");
                }
            }
        });
        JdbcNotificationJournal firstReplica =
                new JdbcNotificationJournal(intercepted, SecretCipher.fromBase64(Optional.empty()));
        JdbcNotificationJournal secondReplica =
                new JdbcNotificationJournal(dataSource, SecretCipher.fromBase64(Optional.empty()));

        Future<Integer> first = executor.submit(() -> firstReplica.deleteOlderThan(2L, 1));
        assertThat(firstDeleteReached.await(5, TimeUnit.SECONDS)).isTrue();

        Future<Integer> second = executor.submit(() -> secondReplica.deleteOlderThan(2L, 1));
        assertThatThrownBy(() -> second.get(150, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);

        releaseFirstDelete.countDown();

        assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(1);
        assertThat(second.get(5, TimeUnit.SECONDS)).isEqualTo(1);
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("SELECT COUNT(*) FROM clever_notification_event WHERE published_at<2");
                var rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isZero();
        }
    }

    @Test
    void listChangedDropsUnusedEntityKeyAndWorksWithoutEncryptionKey() throws Exception {
        JdbcNotificationJournal journal =
                new JdbcNotificationJournal(dataSource, SecretCipher.fromBase64(Optional.empty()));
        NotificationEventDraft draft = new NotificationEventDraft(
                NotificationEventType.TOOLS_LIST_CHANGED,
                "tools.read",
                Visibility.PUBLIC,
                null,
                null,
                null,
                null,
                "tool-1",
                "sensitive-tool-name",
                Set.of(),
                null,
                System.currentTimeMillis());

        long sequence = journal.publish(draft);

        NotificationEvent persisted = journal.readAfter(sequence - 1, 10).getFirst();
        assertThat(persisted.entityId()).isEqualTo("tool-1");
        assertThat(persisted.entityKey()).isNull();
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("SELECT entity_key_enc FROM clever_notification_event WHERE sequence=?")) {
            ps.setLong(1, sequence);
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isNull();
            }
        }
    }

    private static NotificationEventDraft event(String id) {
        return new NotificationEventDraft(
                NotificationEventType.TOOLS_LIST_CHANGED,
                "tools.read",
                Visibility.PUBLIC,
                null,
                null,
                null,
                "gateway-1",
                id,
                null,
                Set.of(),
                null,
                System.currentTimeMillis());
    }

    private static DataSource intercept(DataSource delegate, SqlInterceptor interceptor) {
        return new InterceptingDataSource(delegate, interceptor);
    }

    private static Connection wrapConnection(Connection delegate, SqlInterceptor interceptor) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                    Object value = invoke(method, delegate, args);
                    if ("prepareStatement".equals(method.getName())
                            && args != null
                            && args.length > 0
                            && args[0] instanceof String sql
                            && value instanceof PreparedStatement statement) {
                        return wrapStatement(statement, sql, interceptor);
                    }
                    return value;
                });
    }

    private static PreparedStatement wrapStatement(PreparedStatement delegate, String sql, SqlInterceptor interceptor) {
        return (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[] {PreparedStatement.class},
                (proxy, method, args) -> {
                    if ("executeQuery".equals(method.getName())
                            || "executeUpdate".equals(method.getName())
                            || "executeBatch".equals(method.getName())) {
                        interceptor.before(sql, method.getName());
                    }
                    return invoke(method, delegate, args);
                });
    }

    private static Object invoke(Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    @FunctionalInterface
    private interface SqlInterceptor {
        void before(String sql, String method) throws Exception;
    }

    private static final class InterceptingDataSource implements DataSource {
        private final DataSource delegate;
        private final SqlInterceptor interceptor;

        private InterceptingDataSource(DataSource delegate, SqlInterceptor interceptor) {
            this.delegate = delegate;
            this.interceptor = interceptor;
        }

        @Override
        public Connection getConnection() throws SQLException {
            return wrapConnection(delegate.getConnection(), interceptor);
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return wrapConnection(delegate.getConnection(username, password), interceptor);
        }

        @Override
        public PrintWriter getLogWriter() throws SQLException {
            return delegate.getLogWriter();
        }

        @Override
        public void setLogWriter(PrintWriter out) throws SQLException {
            delegate.setLogWriter(out);
        }

        @Override
        public void setLoginTimeout(int seconds) throws SQLException {
            delegate.setLoginTimeout(seconds);
        }

        @Override
        public int getLoginTimeout() throws SQLException {
            return delegate.getLoginTimeout();
        }

        @Override
        public Logger getParentLogger() {
            return Logger.getLogger("global");
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            return delegate.unwrap(iface);
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) throws SQLException {
            return delegate.isWrapperFor(iface);
        }
    }
}
