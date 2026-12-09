package icu.funkye.clever;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.*;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.DatabaseDialect;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Real database network interruption and committed-but-unacknowledged audit writes. */
class DataPlaneAuditJdbcContractTest {
    @Test
    void postgres() throws Exception {
        run("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    void mysql() throws Exception {
        run("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    private static void run(String database, DatabaseDialect dialect) throws Exception {
        assumeTrue("true".equals(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")));
        String prefix = "CLEVER_TEST_" + database + "_";
        String url = System.getenv(prefix + "URL");
        assumeTrue(url != null && !url.isBlank());
        String user = System.getenv(prefix + "USER");
        String password = System.getenv(prefix + "PASSWORD");
        URI target = URI.create(url.substring("jdbc:".length()));
        String marker = "audit-contract-" + UUID.randomUUID();
        String second = marker + "-ack";
        int port = target.getPort() > 0 ? target.getPort() : database.equals("POSTGRES") ? 5432 : 3306;
        try (var direct = pool(url, user, password);
                var proxy = new SnapshotDatabaseProxy(target.getHost(), port)) {
            new JdbcSchemaMigrator(direct, dialect).migrate();
            String proxied = "jdbc:" + target.getScheme() + "://127.0.0.1:" + proxy.port() + target.getRawPath()
                    + (target.getRawQuery() == null ? "" : "?" + target.getRawQuery());
            persistSecurityEvent(direct);
            try (var source = pool(proxied, user, password)) {
                var jdbc = new JdbcAuditTrailStore(source);
                var failureSeen = new CountDownLatch(1);
                var attempts = new AtomicInteger();
                AuditTrailStore interrupted = new AuditTrailStore() {
                    public void append(AuditRecord record) throws Exception {
                        attempts.incrementAndGet();
                        try {
                            jdbc.append(record);
                        } catch (Exception failure) {
                            failureSeen.countDown();
                            throw failure;
                        }
                    }

                    public Optional<AuditRecord> get(String id) throws Exception {
                        return jdbc.get(id);
                    }

                    public List<AuditRecord> search(AuditQuery query) throws Exception {
                        return jdbc.search(query);
                    }
                };
                var metrics = new PlatformRuntimeMetrics();
                var audit = new DataPlaneAuditService(
                        new AuditTrailService(interrupted, null, metrics),
                        new DataPlaneAuditSettings(true, 10, 3, 1_000));
                try {
                    proxy.disconnect();
                    audit.success(request(marker), null, "tools/list", DataPlaneAuditService.toolsList());
                    assertThat(failureSeen.await(20, TimeUnit.SECONDS)).isTrue();
                    proxy.reconnect();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                    while (count(direct, marker) == 0 && System.nanoTime() < deadline) Thread.sleep(50);
                    assertThat(count(direct, marker)).isEqualTo(1);
                    assertThat(attempts.get()).isGreaterThanOrEqualTo(2).isLessThanOrEqualTo(4);
                } finally {
                    proxy.reconnect();
                    audit.close();
                }
                var acknowledgedAttempts = new AtomicInteger();
                AuditTrailStore lostAck = new AuditTrailStore() {
                    public void append(AuditRecord record) throws Exception {
                        int attempt = acknowledgedAttempts.incrementAndGet();
                        jdbc.append(record);
                        if (attempt == 1) throw new SQLException("acknowledgement lost", "08006");
                    }

                    public Optional<AuditRecord> get(String id) throws Exception {
                        return jdbc.get(id);
                    }

                    public List<AuditRecord> search(AuditQuery query) throws Exception {
                        return jdbc.search(query);
                    }
                };
                var ackMetrics = new PlatformRuntimeMetrics();
                var ackAudit = new DataPlaneAuditService(
                        new AuditTrailService(lostAck, null, ackMetrics), new DataPlaneAuditSettings(true, 10, 3, 10));
                try {
                    ackAudit.success(request(second), null, "tools/list", DataPlaneAuditService.toolsList());
                } finally {
                    ackAudit.close();
                }
                assertThat(count(direct, second)).isEqualTo(1);
                assertThat(acknowledgedAttempts).hasValue(2);
                assertThat(ackMetrics.prometheus())
                        .contains("clever_audit_writes_succeeded_total 1\n")
                        .contains("clever_audit_data_plane_dropped_total 0\n");
            } finally {
                try (var c = direct.getConnection();
                        var statement =
                                c.prepareStatement("DELETE FROM clever_audit_trail WHERE correlation_id IN (?,?)")) {
                    statement.setString(1, marker);
                    statement.setString(2, second);
                    statement.executeUpdate();
                }
                assertThat(count(direct, marker)).isZero();
                assertThat(count(direct, second)).isZero();
            }
        }
    }

    private static void persistSecurityEvent(HikariDataSource pool) throws Exception {
        var jdbc = new JdbcAuditTrailStore(pool);
        var eventIds = new java.util.ArrayList<String>();
        AuditTrailStore store = new AuditTrailStore() {
            @Override
            public void append(AuditRecord record) throws Exception {
                eventIds.add(record.id());
                jdbc.append(record);
            }

            @Override
            public Optional<AuditRecord> get(String id) throws Exception {
                return jdbc.get(id);
            }

            @Override
            public List<AuditRecord> search(AuditQuery query) throws Exception {
                return jdbc.search(query);
            }
        };
        String userId = UUID.randomUUID().toString();
        String correlationId = UUID.randomUUID().toString();
        try {
            try (var queue = new DataPlaneAuditService(
                    new AuditTrailService(store, null), new DataPlaneAuditSettings(false, 10, 0, 1))) {
                var security = new SecurityAuditService(queue, true, false);
                security.record(
                        SecurityAuditService.Operation.LOCAL_SESSION, SecurityAuditService.Outcome.CREDENTIAL_REJECTED);
                security.record(
                        SecurityAuditService.Operation.LLM,
                        SecurityAuditService.Outcome.ACCESS_DENIED,
                        userId,
                        correlationId);
            }
            assertThat(eventIds).hasSize(2);
            assertThat(jdbc.get(eventIds.getFirst())).hasValueSatisfying(event -> {
                assertThat(event.correlationId()).isEqualTo(event.id());
                assertThat(event.resourceType()).isEqualTo("security_event");
                assertThat(event.resourceName()).isEqualTo("local_session");
                assertThat(event.userId()).isNull();
                assertThat(event.userEmail()).isNull();
                assertThat(event.success()).isFalse();
                assertThat(event.contextJson()).contains("credential_rejected");
            });
            assertThat(jdbc.search(new AuditQuery(userId, null, "security_event", null, false, null, null, 10, 0)))
                    .singleElement()
                    .satisfies(event -> {
                        assertThat(event.id()).isEqualTo(eventIds.get(1));
                        assertThat(event.correlationId()).isEqualTo(correlationId);
                        assertThat(event.userEmail()).isNull();
                        assertThat(event.contextJson()).contains("access_denied");
                    });
        } finally {
            try (var connection = pool.getConnection();
                    var delete = connection.prepareStatement("DELETE FROM clever_audit_trail WHERE id=?")) {
                for (String id : eventIds) {
                    delete.setString(1, id);
                    delete.executeUpdate();
                }
            }
        }
    }

    private static GatewayRequest request(String correlation) {
        return new GatewayRequest(
                "POST", "/mcp", null, Map.of("x-correlation-id", List.of(correlation)), new byte[0], null);
    }

    private static HikariDataSource pool(String url, String user, String password) {
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        if (user != null) config.setUsername(user);
        if (password != null) config.setPassword(password);
        config.setMaximumPoolSize(2);
        config.setConnectionTimeout(1_000);
        return new HikariDataSource(config);
    }

    private static long count(HikariDataSource ds, String marker) throws SQLException {
        try (var c = ds.getConnection();
                var s = c.prepareStatement("SELECT COUNT(*) FROM clever_audit_trail WHERE correlation_id=?")) {
            s.setString(1, marker);
            try (var rows = s.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }
}
