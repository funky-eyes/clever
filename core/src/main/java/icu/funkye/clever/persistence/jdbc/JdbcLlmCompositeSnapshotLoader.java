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
            PolicyGeneration policyGeneration,
            SubjectGeneration subjectGeneration) {
        public Snapshot(
                JdbcAuthenticationSnapshotLoader.Snapshot authentication,
                JdbcLlmRouteSnapshot routes,
                Map<JdbcLlmUsageStore.PriceKey, LlmSpendStore.Pricing> prices,
                JdbcLlmQuotaSnapshot quotas,
                JdbcLlmBudgetSnapshot budgets,
                PluginRuntimeStore.Snapshot pluginRuntime) {
            this(
                    authentication,
                    routes,
                    prices,
                    quotas,
                    budgets,
                    pluginRuntime,
                    new PolicyGeneration(),
                    new SubjectGeneration());
        }

        public Snapshot {
            prices = Map.copyOf(prices);
            java.util.Objects.requireNonNull(policyGeneration);
            java.util.Objects.requireNonNull(subjectGeneration);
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

        /**
         * Every user record, and every policy input other than a newly issued session, is unchanged. Reuses the
         * non-user comparison so the policy is examined once per publication.
         */
        private boolean samePolicyData(Snapshot other, boolean sameNonUserPolicy) {
            return this == other
                    || (other != null && sameNonUserPolicy && authentication.sameUsers(other.authentication));
        }

        /**
         * Whether the policy that is not a user record is unchanged: tokens, workload and OIDC state, routing,
         * prices, quotas, budgets and plugin runtime. A newly issued session is not a change. Any other change
         * here can alter what any subject may do, so it must start a new identity for every subject.
         */
        private boolean sameNonUserPolicy(Snapshot other) {
            return other != null
                    && authentication.sameDataExceptUsers(other.authentication)
                    && sameRoutingConfiguration(other);
        }

        private boolean sameRoutingConfiguration(Snapshot other) {
            return routes.samePolicyData(other.routes)
                    && prices.equals(other.prices)
                    && quotas.sameConfiguration(other.quotas)
                    && budgets.sameConfiguration(other.budgets)
                    && java.util.Objects.equals(pluginRuntime, other.pluginRuntime);
        }

        /**
         * Called before each publication attempt; an expired predecessor must never confer its identity. A
         * subject keeps its identity across a change that left its own user record untouched, and never across a
         * change that did, even one later reverted.
         */
        public static void preparePublication(Snapshot previous, Snapshot candidate) {
            boolean sameNonUserPolicy = previous != null && previous.sameNonUserPolicy(candidate);
            boolean samePolicy = previous != null && previous.samePolicyData(candidate, sameNonUserPolicy);
            candidate.policyGeneration.identity = samePolicy ? previous.policyGeneration.identity : new Object();
            if (!sameNonUserPolicy) {
                candidate.subjectGeneration.reset();
                return;
            }
            if (samePolicy) {
                candidate.subjectGeneration.reuse(previous.subjectGeneration);
                return;
            }
            candidate.subjectGeneration.inherit(
                    previous.subjectGeneration,
                    previous.authentication.changedUsers(candidate.authentication),
                    candidate.authentication);
        }

        /**
         * The identity this publication gives to {@code subject}, or null when the snapshot cannot vouch for it:
         * an unknown, disabled or absent subject is never exempted from a later change. Compare identities,
         * never snapshot content.
         */
        public SubjectIdentity subjectIdentity(String subject) {
            if (authentication == null || !authentication.hasEnabledUser(subject)) return null;
            return new SubjectIdentity(subject, subjectGeneration.identityOf(subject));
        }

        /** Whether this publication still gives {@code bound} the identity it was bound with. */
        /** Number of subjects that carry an identity of their own. Package-private, for tests of the table. */
        int entries() {
            return subjectGeneration.size();
        }

        /** Whether this publication and {@code other} share one identity table. Package-private, for tests. */
        boolean sameTable(Snapshot other) {
            return subjectGeneration.sameTable(other.subjectGeneration);
        }

        /** Whether this publication still gives {@code bound} the identity it was bound with. */
        public boolean carriesSubjectIdentity(Object bound) {
            return bound instanceof SubjectIdentity identity
                    && authentication != null
                    && authentication.hasEnabledUser(identity.subject())
                    && subjectGeneration.identityOf(identity.subject()) == identity.identity();
        }

        /** A subject together with the identity one publication gave it. Opaque to every other package. */
        public record SubjectIdentity(String subject, Object identity) {
            public SubjectIdentity {
                java.util.Objects.requireNonNull(subject);
                java.util.Objects.requireNonNull(identity);
            }

            @Override
            public String toString() {
                return "SubjectIdentity[" + subject + "]";
            }
        }

        public boolean samePolicyGeneration(Snapshot other) {
            return other != null && policyGeneration.identity == other.policyGeneration.identity;
        }
    }

    /**
     * Per-subject identities of one publication. Subjects not named in {@link #changed} share {@code identity};
     * the named ones each carry their own. Looking one up is a constant-time map probe. The table is immutable and
     * is never edited after publication: a later publication either reuses it as it is or builds a new one.
     */
    static final class SubjectGeneration {
        private Object identity = new Object();
        private java.util.Map<String, Object> changed = java.util.Map.of();

        /** Continues the predecessor without any change: nothing is copied or allocated. */
        void reuse(SubjectGeneration predecessor) {
            identity = predecessor.identity;
            changed = predecessor.changed;
        }

        /** Starts a new identity for every subject; nothing published earlier can be reached again. */
        void reset() {
            identity = new Object();
            changed = java.util.Map.of();
        }

        /**
         * Continues the predecessor's table when only user records changed. A changed subject starts a new
         * identity if the new snapshot can still vouch for it, and loses its entry otherwise because it was
         * deleted or disabled. So a subject never returns to an earlier identity and never keeps an entry it can
         * no longer use. Everything else is carried over unchanged.
         */
        void inherit(
                SubjectGeneration predecessor,
                java.util.Set<String> changedUsers,
                JdbcAuthenticationSnapshotLoader.Snapshot current) {
            identity = predecessor.identity;
            var next = new java.util.HashMap<String, Object>(predecessor.changed);
            for (String subject : changedUsers) {
                if (current.hasEnabledUser(subject)) next.put(subject, new Object());
                else next.remove(subject);
            }
            changed = java.util.Map.copyOf(next);
        }

        Object identityOf(String subject) {
            Object value = changed.get(subject);
            return value != null ? value : identity;
        }

        int size() {
            return changed.size();
        }

        boolean sameTable(SubjectGeneration other) {
            return identity == other.identity && changed == other.changed;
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
        // Time passing between scans is not a revocation. Requests still check their own clock.
        long cutoff = authentication.expiryCutoff();
        // Accounting counters and cooldowns can move continuously. Validate the permissions, credentials
        // and policy configuration, then return the newer observation including its current counters.
        return JdbcSnapshotRead.load(
                primary,
                connection -> read(connection, cutoff),
                (previous, current) -> previous.authentication().sameDataExceptAddedSessions(current.authentication())
                        && previous.sameRoutingConfiguration(current),
                // Only publish sessions present in both scans. Counters and cooldowns can advance independently.
                (previous, current) -> new Snapshot(
                        previous.authentication(),
                        current.routes(),
                        current.prices(),
                        current.quotas(),
                        current.budgets(),
                        current.pluginRuntime(),
                        current.policyGeneration(),
                        current.subjectGeneration()));
    }

    private Snapshot read(Connection connection, long cutoff) throws Exception {
        return new Snapshot(
                authentication.load(connection, cutoff),
                JdbcLlmRouteSnapshot.load(connection, registry, cutoff),
                JdbcLlmUsageStore.loadPrices(connection),
                JdbcLlmQuotaSnapshot.load(connection),
                JdbcLlmBudgetSnapshot.load(connection),
                pluginRuntime ? JdbcPluginRuntimeStore.snapshot(connection) : null);
    }
}
