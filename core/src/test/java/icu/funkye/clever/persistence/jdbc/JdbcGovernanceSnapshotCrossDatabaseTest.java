package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.governance.GatewayGovernanceStore;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Requires dedicated empty disposable databases; the absence check scans whole policy tables. */
class JdbcGovernanceSnapshotCrossDatabaseTest {
    @Test
    void postgresTransactionRetainsOneGeneration() throws Exception {
        exercise("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    void mysqlTransactionRetainsOneGeneration() throws Exception {
        exercise("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    private static void exercise(String type, StandardDatabaseDialect dialect) throws Exception {
        assumeTrue("true".equals(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")), "dedicated database required");
        String url = System.getenv("CLEVER_TEST_" + type + "_URL");
        assumeTrue(url != null && !url.isBlank(), "dedicated database URL required");
        HikariConfig cfg = new HikariConfig();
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
                snapshot.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                snapshot.setAutoCommit(false);
                assertThat(JdbcGovernanceSnapshotLoader.load(snapshot, capabilities)
                                .globallyEmpty())
                        .isTrue();
                var header = store.saveHeaderPolicy(
                        new GatewayGovernanceStore.HeaderPolicy(id, Set.of("x-safe"), Set.of(), 0, 0), null);
                var circuit =
                        store.saveCircuitBreakerPolicy(GatewayGovernanceStore.CircuitBreakerPolicy.defaults(id), null);
                var old = JdbcGovernanceSnapshotLoader.load(snapshot, capabilities);
                assertThat(old.globallyEmpty()).isTrue();
                snapshot.commit();
                var fresh = JdbcGovernanceSnapshotLoader.load(snapshot, capabilities);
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
