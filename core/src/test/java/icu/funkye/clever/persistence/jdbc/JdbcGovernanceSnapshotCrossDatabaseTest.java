package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.governance.GatewayGovernanceService;
import icu.funkye.clever.governance.GatewayGovernanceStore;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Requires dedicated empty disposable databases; the absence check scans whole policy tables. */
class JdbcGovernanceSnapshotCrossDatabaseTest {
    @Test
    void postgresTransactionSeesCommittedPolicies() throws Exception {
        exercise("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    void mysqlTransactionSeesCommittedPolicies() throws Exception {
        exercise("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    @Test
    void postgresReplicaPolicyRefreshAndCircuitStateAreIndependent() throws Exception {
        exerciseReplicaPolicy("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    void mysqlReplicaPolicyRefreshAndCircuitStateAreIndependent() throws Exception {
        exerciseReplicaPolicy("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    private static void exerciseReplicaPolicy(String type, StandardDatabaseDialect dialect) throws Exception {
        assumeTrue("true".equals(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")), "dedicated database required");
        String url = System.getenv("CLEVER_TEST_" + type + "_URL");
        assumeTrue(url != null && !url.isBlank(), "dedicated database URL required");
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(url);
        cfg.setUsername(System.getenv("CLEVER_TEST_" + type + "_USER"));
        cfg.setPassword(System.getenv("CLEVER_TEST_" + type + "_PASSWORD"));
        cfg.setMaximumPoolSize(6);
        try (var ds = new HikariDataSource(cfg)) {
            new JdbcSchemaMigrator(ds, dialect).migrate();
            var registry = new JdbcRegistryStore(ds, SecretCipher.fromBase64(Optional.empty()));
            var store = new JdbcGatewayGovernanceStore(ds);
            String id = UUID.randomUUID().toString();
            registry.createGateway(new GatewayRecord(
                    id,
                    id,
                    "http://127.0.0.1:1/mcp",
                    "streamable-http",
                    "open",
                    null,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    Map.of(),
                    List.of(),
                    1,
                    1,
                    1,
                    0,
                    0,
                    0));
            try {
                var policy = store.saveCircuitBreakerPolicy(
                        new GatewayGovernanceStore.CircuitBreakerPolicy(id, true, 1, 1, 30, 1, 0, 0), null);
                try {
                    for (var gateway : registry.listGateways()) {
                        store.headerPolicy(gateway.id());
                        store.circuitBreakerPolicy(gateway.id());
                    }
                } catch (Exception failure) {
                    StackTraceElement location = failure.getStackTrace()[0];
                    throw new AssertionError("Governance fixture read failed: "
                            + failure.getClass().getName() + " at " + location.getClassName() + "."
                            + location.getMethodName() + ":" + location.getLineNumber());
                }
                try (var first = new GatewayGovernanceService(
                                store, registry, Duration.ofMillis(100), Duration.ofSeconds(5));
                        var second = new GatewayGovernanceService(
                                store, registry, Duration.ofMillis(100), Duration.ofSeconds(5))) {
                    awaitPolicy(first, id, policy.version());
                    awaitPolicy(second, id, policy.version());
                    var admission = first.localAdmission(first.localView(id), id);
                    assertThat(admission.allowed()).isTrue();
                    admission.complete(true, false, System.currentTimeMillis());
                    assertThat(first.localCircuitSnapshot(id).state())
                            .isEqualTo(GatewayGovernanceStore.CircuitState.OPEN);
                    assertThat(second.localCircuitSnapshot(id).state())
                            .isEqualTo(GatewayGovernanceStore.CircuitState.CLOSED);
                    policy = store.saveCircuitBreakerPolicy(
                            new GatewayGovernanceStore.CircuitBreakerPolicy(id, true, 2, 1, 30, 1, 0, 0),
                            policy.version());
                    awaitPolicy(first, id, policy.version());
                    awaitPolicy(second, id, policy.version());
                    assertThat(first.localCircuitSnapshot(id).state())
                            .isEqualTo(GatewayGovernanceStore.CircuitState.CLOSED);
                }
            } finally {
                var policy = store.circuitBreakerPolicy(id);
                if (policy.isPresent())
                    store.deleteCircuitBreakerPolicy(id, policy.get().version());
                registry.deleteGateway(id);
            }
        }
    }

    private static void awaitPolicy(GatewayGovernanceService service, String id, long version) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (true) {
            try {
                var value = service.localView(id).circuits().get(id);
                if (value != null && value.version() == version) return;
            } catch (icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException ignored) {
                // Wait for the background snapshot to publish.
            }
            if (System.nanoTime() >= deadline) throw new AssertionError("policy snapshot did not refresh");
            Thread.sleep(20);
        }
    }

    private static void exercise(String type, StandardDatabaseDialect dialect) throws Exception {
        assumeTrue("true".equals(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")), "dedicated database required");
        String url = System.getenv("CLEVER_TEST_" + type + "_URL");
        assumeTrue(url != null && !url.isBlank(), "dedicated database URL required");
        HikariConfig cfg = new HikariConfig();
        cfg.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
        cfg.setJdbcUrl(url);
        cfg.setUsername(System.getenv("CLEVER_TEST_" + type + "_USER"));
        cfg.setPassword(System.getenv("CLEVER_TEST_" + type + "_PASSWORD"));
        cfg.setMaximumPoolSize(4);
        try (var ds = new HikariDataSource(cfg)) {
            new JdbcSchemaMigrator(ds, dialect).migrate();
            var store = new JdbcGatewayGovernanceStore(ds);
            String id = "gateway-" + UUID.randomUUID();
            var capabilities = new JdbcGovernanceSnapshotLoader.Capabilities(true);
            try (Connection snapshot = ds.getConnection()) {
                snapshot.setAutoCommit(false);
                var old = JdbcGovernanceSnapshotLoader.load(snapshot, capabilities);
                assertThat(old.globallyEmpty()).isTrue();
                var header = store.saveHeaderPolicy(
                        new GatewayGovernanceStore.HeaderPolicy(id, Set.of("x-safe"), Set.of(), 0, 0), null);
                var circuit =
                        store.saveCircuitBreakerPolicy(GatewayGovernanceStore.CircuitBreakerPolicy.defaults(id), null);
                var committed = JdbcGovernanceSnapshotLoader.load(snapshot, capabilities);
                assertThat(old.globallyEmpty()).isTrue();
                assertThat(committed.headerPoliciesPresent()).isTrue();
                assertThat(committed.circuitPoliciesPresent()).isTrue();
                snapshot.commit();
                var fresh = JdbcGovernanceSnapshotLoader.load(snapshot, capabilities);
                assertThat(fresh).isEqualTo(committed);
                assertThat(fresh.headerPoliciesPresent()).isTrue();
                assertThat(fresh.circuitPoliciesPresent()).isTrue();
                assertThat(fresh.globallyEmpty()).isFalse();
                snapshot.commit();
                store.deleteHeaderPolicy(id, header.version());
                store.deleteCircuitBreakerPolicy(id, circuit.version());
            }
        }
    }
}
