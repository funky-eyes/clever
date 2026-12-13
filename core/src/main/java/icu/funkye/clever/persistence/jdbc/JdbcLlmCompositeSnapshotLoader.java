package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmCallerStore;
import icu.funkye.clever.llm.LlmProviderAccountStore;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmSpendStore;
import icu.funkye.clever.llm.LlmUsageStore;
import icu.funkye.clever.persistence.StoreRegistry;
import icu.funkye.clever.plugins.PluginRuntimeStore;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.Map;

/** Captures LLM grants and caller authentication from a single primary transaction. */
public final class JdbcLlmCompositeSnapshotLoader {
    public record Snapshot(
            JdbcAuthenticationSnapshotLoader.Snapshot authentication,
            JdbcLlmRouteSnapshot routes,
            Map<JdbcLlmUsageStore.PriceKey, LlmSpendStore.Pricing> prices,
            JdbcLlmQuotaSnapshot quotas,
            JdbcLlmBudgetSnapshot budgets,
            PluginRuntimeStore.Snapshot pluginRuntime,
            PolicyGeneration policyGeneration) {
        public Snapshot(
                JdbcAuthenticationSnapshotLoader.Snapshot authentication,
                JdbcLlmRouteSnapshot routes,
                Map<JdbcLlmUsageStore.PriceKey, LlmSpendStore.Pricing> prices,
                JdbcLlmQuotaSnapshot quotas,
                JdbcLlmBudgetSnapshot budgets,
                PluginRuntimeStore.Snapshot pluginRuntime) {
            this(authentication, routes, prices, quotas, budgets, pluginRuntime, new PolicyGeneration());
        }

        public Snapshot {
            prices = Map.copyOf(prices);
            java.util.Objects.requireNonNull(policyGeneration);
        }

        public <T> T dispatch(
                String tokenId,
                LlmRegistry.Route selected,
                LlmProviderAccountStore.Selection account,
                String localTokenOwner,
                UpstreamTargetPolicy targets,
                LlmCallerStore.Recheck guard,
                LlmRegistry.Dispatch<T> transport)
                throws Exception {
            String member = localTokenOwner != null && authentication.activeMember(localTokenOwner, selected.teamId())
                    ? localTokenOwner
                    : null;
            return routes.dispatch(tokenId, selected, account, member, targets, guard, transport);
        }

        public boolean sameData(Snapshot other) {
            return other != null
                    && authentication.sameData(other.authentication)
                    && routes.sameData(other.routes)
                    && prices.equals(other.prices)
                    && quotas.sameConfiguration(other.quotas)
                    // A new window or spend balance must be published even when policy is unchanged.
                    && budgets.equals(other.budgets)
                    && java.util.Objects.equals(pluginRuntime, other.pluginRuntime);
        }

        private boolean samePolicyData(Snapshot other) {
            return this == other
                    || (other != null
                            && authentication.sameDataExceptAddedSessions(other.authentication)
                            && routes.samePolicyData(other.routes)
                            && prices.equals(other.prices)
                            && quotas.sameConfiguration(other.quotas)
                            && budgets.sameConfiguration(other.budgets)
                            && java.util.Objects.equals(pluginRuntime, other.pluginRuntime));
        }

        /** Called before each publication attempt; an expired predecessor must never confer its identity. */
        public static void preparePublication(Snapshot previous, Snapshot candidate) {
            candidate.policyGeneration.identity = previous != null && previous.samePolicyData(candidate)
                    ? previous.policyGeneration.identity
                    : new Object();
        }

        public boolean samePolicyGeneration(Snapshot other) {
            return other != null && policyGeneration.identity == other.policyGeneration.identity;
        }
    }

    /** Identity changes whenever a published security or policy input changes, including change-and-revert. */
    public static final class PolicyGeneration {
        private Object identity = new Object();

        private PolicyGeneration() {}
    }

    private final DataSource primary;
    private final JdbcAuthenticationSnapshotLoader authentication;
    private final JdbcLlmRegistry registry;
    private final boolean pluginRuntime;

    private JdbcLlmCompositeSnapshotLoader(DataSource primary, JdbcLlmRegistry registry, boolean pluginRuntime) {
        this.primary = primary;
        this.registry = registry;
        this.pluginRuntime = pluginRuntime;
        this.authentication = new JdbcAuthenticationSnapshotLoader(primary);
    }

    public static JdbcLlmCompositeSnapshotLoader forVerifiedStores(StoreRegistry stores) {
        var domain = JdbcCompositeSnapshotStoreDomain.verify(stores);
        var primary = domain.primary();
        var caller = stores.require(LlmCallerStore.class);
        if (!(caller instanceof JdbcLlmRegistry registry)
                || stores.require(LlmRegistry.class) != registry
                || !registry.usesDataSource(primary)
                || !(stores.require(LlmProviderAccountStore.class) instanceof JdbcLlmProviderAccountStore accounts)
                || !accounts.usesDataSource(primary)
                || !registry.sharesCipher(accounts)
                || !(stores.require(LlmUsageStore.class) instanceof JdbcLlmUsageStore usage)
                || !usage.usesDataSource(primary)) {
            throw new IllegalStateException("LLM snapshot stores must share the verified JDBC transaction domain");
        }
        var runtime = stores.find(PluginRuntimeStore.class).orElse(null);
        boolean pluginRuntime = runtime instanceof JdbcPluginRuntimeStore jdbc && jdbc.usesDataSource(primary);
        return new JdbcLlmCompositeSnapshotLoader(primary, registry, pluginRuntime);
    }

    public Snapshot load() throws Exception {
        try (Connection connection = primary.getConnection()) {
            connection.setReadOnly(true);
            int isolation = "H2".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName())
                    ? Connection.TRANSACTION_SERIALIZABLE
                    : Connection.TRANSACTION_REPEATABLE_READ;
            connection.setTransactionIsolation(isolation);
            if (connection.getTransactionIsolation() != isolation) {
                throw new IllegalStateException("Consistent snapshot isolation required");
            }
            connection.setAutoCommit(false);
            try {
                var result = new Snapshot(
                        authentication.load(connection),
                        JdbcLlmRouteSnapshot.load(connection, registry),
                        JdbcLlmUsageStore.loadPrices(connection),
                        JdbcLlmQuotaSnapshot.load(connection),
                        JdbcLlmBudgetSnapshot.load(connection),
                        pluginRuntime ? JdbcPluginRuntimeStore.snapshot(connection) : null);
                connection.commit();
                return result;
            } catch (Exception | Error failure) {
                try {
                    connection.rollback();
                } catch (Exception rollback) {
                    failure.addSuppressed(rollback);
                }
                throw failure;
            }
        }
    }
}
