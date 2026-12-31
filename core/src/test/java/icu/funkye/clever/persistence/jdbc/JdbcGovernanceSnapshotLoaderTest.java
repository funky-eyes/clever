package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.governance.GatewayGovernanceStore;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.StoreRegistry;
import icu.funkye.clever.security.SecretCipher;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcGovernanceSnapshotLoaderTest {
    @Test
    void storeMustBeExactFactoryOwnedTransactionDomain() throws Exception {
        String url = "jdbc:h2:mem:governance-domain-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        var cipher = SecretCipher.fromBase64(Optional.empty());
        try (var first = new JdbcStorageBackend(config(url), cipher);
                var second = new JdbcStorageBackend(config(url), cipher)) {
            var stores = first.stores();
            var primary = JdbcCompositeSnapshotStoreDomain.verify(stores).primary();
            assertThat(JdbcGovernanceSnapshotStoreDomain.verify(stores, primary).store())
                    .isTrue();
            assertThat(JdbcGovernanceSnapshotStoreDomain.verify(copy(stores, null), primary)
                            .store())
                    .isFalse();
            assertThatThrownBy(() -> JdbcGovernanceSnapshotStoreDomain.verify(
                            copy(stores, second.stores().require(GatewayGovernanceStore.class)), primary))
                    .isInstanceOf(IllegalStateException.class);
            var wrapper = (GatewayGovernanceStore) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {GatewayGovernanceStore.class}, (p, m, a) -> null);
            assertThatThrownBy(() -> JdbcGovernanceSnapshotStoreDomain.verify(copy(stores, wrapper), primary))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> JdbcGovernanceSnapshotStoreDomain.verify(stores, new JdbcDataSource()))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void onlyGloballyEmptyConsistentTablesQualify() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:governance-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        var store = new JdbcGatewayGovernanceStore(ds);
        try (Connection c = ds.getConnection()) {
            var caps = new JdbcGovernanceSnapshotLoader.Capabilities(true);
            try (var sql = c.createStatement()) {
                sql.execute("SET QUERY_STATISTICS TRUE");
            }
            assertThatThrownBy(() -> JdbcGovernanceSnapshotLoader.load(c, caps))
                    .isInstanceOf(IllegalArgumentException.class);
            try (Connection invalid = ds.getConnection()) {
                invalid.setTransactionIsolation(Connection.TRANSACTION_READ_UNCOMMITTED);
                invalid.setAutoCommit(false);
                assertThatThrownBy(() -> JdbcGovernanceSnapshotLoader.load(invalid, caps))
                        .isInstanceOf(IllegalArgumentException.class);
            }
            c.setAutoCommit(false);
            assertThat(JdbcGovernanceSnapshotLoader.load(c, caps).globallyEmpty())
                    .isTrue();
            assertThat(JdbcGovernanceSnapshotLoader.load(c, new JdbcGovernanceSnapshotLoader.Capabilities(false))
                            .globallyEmpty())
                    .isFalse();
            // A policy move between two statements must never manufacture a globally empty view.
            try (var sql = c.createStatement();
                    var rows = sql.executeQuery(
                            """
                            SELECT SUM(EXECUTION_COUNT) FROM INFORMATION_SCHEMA.QUERY_STATISTICS
                            WHERE UPPER(SQL_STATEMENT) LIKE '%CLEVER_GATEWAY_%'
                              AND UPPER(SQL_STATEMENT) NOT LIKE '%QUERY_STATISTICS%'
                            """)) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong(1)).isEqualTo(1);
            }
            c.commit();

            var header = store.saveHeaderPolicy(
                    new GatewayGovernanceStore.HeaderPolicy("Gw-A", Set.of("x-a"), Set.of(), 0, 0), null);
            var withHeader = JdbcGovernanceSnapshotLoader.load(c, caps);
            assertThat(withHeader.headerPoliciesPresent()).isTrue();
            assertThat(withHeader.globallyEmpty()).isFalse();
            store.deleteHeaderPolicy("Gw-A", header.version());
            store.saveCircuitBreakerPolicy(GatewayGovernanceStore.CircuitBreakerPolicy.defaults("Gw-B"), null);
            var withCircuit = JdbcGovernanceSnapshotLoader.load(c, caps);
            assertThat(withHeader.headerPoliciesPresent()).isTrue();
            assertThat(withHeader.circuitPoliciesPresent()).isFalse();
            assertThat(withCircuit.headerPoliciesPresent()).isFalse();
            assertThat(withCircuit.circuitPoliciesPresent()).isTrue();
            assertThat(withCircuit.globallyEmpty()).isFalse();
            c.commit();
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static StoreRegistry copy(StoreRegistry source, GatewayGovernanceStore replacement) {
        var builder = StoreRegistry.builder();
        source.capabilities().forEach((key, value) -> {
            if (key != GatewayGovernanceStore.class) builder.add((Class) key, value);
            else if (replacement != null) builder.add(GatewayGovernanceStore.class, replacement);
        });
        return builder.build();
    }

    private static CleverConfig config(String url) throws Exception {
        CleverConfig defaults = CleverConfig.fromSystem();
        var components = CleverConfig.class.getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] values = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
            values[i] = switch (components[i].getName()) {
                case "databaseUrl" -> url;
                case "databaseDialect" -> "h2";
                case "databaseUser" -> "sa";
                case "databasePassword" -> "";
                case "databaseMaxPoolSize" -> 5;
                default -> components[i].getAccessor().invoke(defaults);
            };
        }
        return CleverConfig.class.getDeclaredConstructor(types).newInstance(values);
    }
}
